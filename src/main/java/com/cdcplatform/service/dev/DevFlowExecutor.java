package com.cdcplatform.service.dev;

import com.cdcplatform.config.DevProperties;
import com.cdcplatform.model.SourceConfig;
import com.cdcplatform.model.TargetConfig;
import com.cdcplatform.model.dev.DevFlow;
import com.cdcplatform.model.dev.DevGraph;
import com.cdcplatform.model.dev.DevGraph.DevNode;
import com.cdcplatform.repository.ConfigRepository;
import com.cdcplatform.repository.DevFlowRepository;
import com.cdcplatform.service.dev.DevNodeReader.ReadResult;
import com.cdcplatform.service.dev.DevTempTableStore.ColumnMeta;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 数据流执行器：校验 → 建运行记录 → 按拓扑序逐节点执行 → 记录每节点结果 → 清理临时表。
 *
 * <p>失败即停。一个节点挂了还继续跑下游，只会产出更难排查的次生错误。
 */
@Service
public class DevFlowExecutor {

    private static final Logger log = LoggerFactory.getLogger(DevFlowExecutor.class);

    /** 高性能模式的批次倍数：批大一点，提交次数少一点，写入几十万行时差别明显。 */
    private static final int FAST_BATCH_FACTOR = 4;

    private final DevFlowRepository flows;
    private final ConfigRepository configs;
    private final DevGraphValidator validator;
    private final DevNodeReader reader;
    private final DevOperatorSql operators;
    private final DevTargetWriter writer;
    private final DevDatasetReader datasetReader;
    private final DevTempTableStore store;
    private final DevProperties props;
    private final DevFlowChainGuard chains;

    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore permits;
    /** 正在执行的运行 → 取消标志。只存在内存里，进程重启后残留的 RUNNING 由取消接口直接落库。 */
    private final Map<Long, RunToken> tokens = new ConcurrentHashMap<>();
    /**
     * 正在跑的数据流集合，用来做「同一条流同时只跑一个」的门闩。
     *
     * <p>每次运行结束都会清临时表，两条运行并行时会互删中间表；调度器还会叠加自己的一套排队，
     * 但手动触发也要受同一约束，否则手动点两次就能绕过调度器的判断。
     */
    private final Set<Long> activeFlows = ConcurrentHashMap.newKeySet();

    private record RunToken(long flowId, AtomicBoolean canceled) {
    }

    /** 触发来源：手动点「运行」还是调度器到点。落进 {@code dev_flow_run.trigger_type}。 */
    public enum Trigger {
        MANUAL, SCHEDULE;

        public String code() {
            return name();
        }
    }

    public static class RunCanceledException extends RuntimeException {
        public RunCanceledException() {
            super("运行已取消");
        }
    }

    public DevFlowExecutor(DevFlowRepository flows, ConfigRepository configs, DevGraphValidator validator,
                           DevNodeReader reader, DevOperatorSql operators, DevTargetWriter writer,
                           DevDatasetReader datasetReader, DevTempTableStore store, DevProperties props,
                           DevFlowChainGuard chains) {
        this.flows = flows;
        this.configs = configs;
        this.validator = validator;
        this.reader = reader;
        this.operators = operators;
        this.writer = writer;
        this.datasetReader = datasetReader;
        this.store = store;
        this.props = props;
        this.chains = chains;
        this.permits = new Semaphore(Math.max(1, props.getMaxConcurrentRuns()));
    }

    public record PreviewResult(List<String> columns, List<List<Object>> rows, boolean truncated,
                                long elapsedMs, long rowsRead, String note) {
    }

    /** 提交一次运行，立即返回 runId。校验不通过时抛 {@link IllegalArgumentException}（→ 400）。 */
    public long submit(long flowId, String actor) {
        return submit(flowId, actor, Trigger.MANUAL);
    }

    /**
     * 提交一次运行，立即返回 runId。
     *
     * <p>同一数据流同时只允许一个运行：已在跑时抛 {@link IllegalStateException}（→ 409），
     * 调度器会把它当成「排队」信号，手动触发则直接提示用户等待。
     *
     * @throws IllegalArgumentException 图校验不通过（→ 400）
     * @throws IllegalStateException    该数据流正在运行（→ 409）
     */
    public long submit(long flowId, String actor, Trigger trigger) {
        DevFlow flow = flows.flow(flowId);
        DevGraph graph = flows.parseGraph(flow.graphJson());
        var report = validator.validate(graph, true);
        if (!report.valid()) {
            String detail = report.errors().stream()
                    .map(i -> (i.nodeKey() == null ? "" : i.nodeKey() + "：") + i.message())
                    .reduce((a, b) -> a + "；" + b).orElse("数据流校验未通过");
            throw new IllegalArgumentException(detail);
        }
        // 跨数据流的引用（子任务）要单独查：成环、引用不存在都会在运行中途炸
        chains.requireValid(flowId, graph);
        // 先抢门闩再落库：反过来的话，两个并发请求会各写一条 RUNNING 才发现冲突
        if (!activeFlows.add(flowId)) {
            throw new IllegalStateException("数据流正在运行，请等待本次运行结束后再触发");
        }
        long runId;
        try {
            if (flows.hasRunningRun(flowId)) {
                // 进程重启或多实例时的兜底：库里还有 RUNNING，说明另一个进程正在跑
                throw new IllegalStateException("数据流正在运行，请等待本次运行结束后再触发");
            }
            runId = flows.startRun(flowId, flow.version(), actor, graph.nodes().size(), flow.graphJson(),
                    (trigger == null ? Trigger.MANUAL : trigger).code());
        } catch (RuntimeException e) {
            activeFlows.remove(flowId);
            throw e;
        }
        RunToken token = new RunToken(flowId, new AtomicBoolean(false));
        tokens.put(runId, token);
        try {
            pool.submit(() -> runAsync(runId, flowId, graph, report, token));
        } catch (RuntimeException e) {
            // 线程池已关闭（进程退出中）：把刚落的 RUNNING 收掉，别留下卡死的门闩
            tokens.remove(runId);
            activeFlows.remove(flowId);
            flows.finishRun(runId, "FAILED", 0, "无法提交运行：" + e.getMessage(), 0, 0);
            throw new IllegalStateException("无法提交运行，请稍后重试");
        }
        return runId;
    }

    private void runAsync(long runId, long flowId, DevGraph graph, DevGraphValidator.Report report, RunToken token) {
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            flows.finishRun(runId, "CANCELED", 0, "运行被中断", 0, 0);
            tokens.remove(runId);
            activeFlows.remove(flowId);
            return;
        }
        try {
            execute(runId, flowId, graph, report.order(), token.canceled());
        } finally {
            tokens.remove(runId);
            permits.release();
            activeFlows.remove(flowId);
            // 只清自己这次运行的表：清空整个 schema 会把并行运行的另一条流删掉
            try {
                store.dropRun(runId);
            } catch (Exception e) {
                log.warn("清理运行 {} 的临时表失败：{}", runId, e.getMessage());
            }
        }
    }

    /** 当前还能同时起几个运行。调度器据此决定这一轮最多触发几条，避免一堆 RUNNING 卡在信号量上。 */
    public int availablePermits() {
        return Math.max(0, permits.availablePermits());
    }

    /** 这条数据流是否正在跑（进程内）。 */
    public boolean isActive(long flowId) {
        return activeFlows.contains(flowId);
    }

    /** 取消一次运行；返回是否找到了内存中的运行标志。 */
    public boolean cancel(long flowId, long runId) {
        var run = flows.run(flowId, runId);
        if (!"RUNNING".equals(run.status()) && !"PENDING".equals(run.status())) {
            throw new IllegalStateException("运行已结束，无法取消");
        }
        RunToken token = tokens.get(runId);
        if (token != null) {
            token.canceled().set(true);
            return true;
        }
        // 进程重启后内存标志已丢失：直接把残留的 RUNNING 落成 CANCELED
        flows.finishRun(runId, "CANCELED", run.rowsWritten(), "运行已取消", run.nodeSucceeded(), 0);
        flows.markFlow(flowId, "CANCELED", run.rowsWritten());
        // 门闩也要放开，否则这条流在重启后永远提示「正在运行」
        boolean stillRunning = tokens.values().stream().anyMatch(item -> item.flowId() == flowId);
        if (!stillRunning) {
            activeFlows.remove(flowId);
        }
        return false;
    }

    /** 取消某个数据流下所有在跑的运行（删除数据流前调用）。 */
    public int cancelFlow(long flowId) {
        int canceled = 0;
        for (var entry : tokens.entrySet()) {
            if (entry.getValue().flowId() == flowId && entry.getValue().canceled().compareAndSet(false, true)) {
                canceled++;
            }
        }
        return canceled;
    }

    private void execute(long runId, long flowId, DevGraph graph, List<String> order, AtomicBoolean canceled) {
        long started = System.currentTimeMillis();
        Map<String, DevNode> byId = new HashMap<>();
        graph.nodes().forEach(node -> byId.put(node.id(), node));

        Map<String, ReadResult> outputs = new HashMap<>();
        int succeeded = 0;
        long written = 0;

        for (String nodeId : order) {
            DevNode node = byId.get(nodeId);
            if (node == null) {
                continue;
            }
            if (canceled.get()) {
                finishCanceled(runId, flowId, written, succeeded, started);
                return;
            }
            long nodeStarted = System.currentTimeMillis();
            long nodeRunId = flows.startNodeRun(runId, node.id(), node.type(), node.displayName());
            try {
                Runnable checkpoint = () -> {
                    if (canceled.get()) {
                        throw new RunCanceledException();
                    }
                };
                NodeResult result = runNode(node, graph, outputs, new Ctx(runId, runId, "", 0, checkpoint));
                outputs.put(node.id(), result.read());
                written += result.written();
                succeeded++;
                flows.finishNodeRun(nodeRunId, "SUCCEEDED", result.read().rows(), result.written(),
                        result.note(), System.currentTimeMillis() - nodeStarted);
            } catch (RunCanceledException e) {
                flows.finishNodeRun(nodeRunId, "CANCELED", 0, 0, "运行已取消",
                        System.currentTimeMillis() - nodeStarted);
                finishCanceled(runId, flowId, written, succeeded, started);
                log.info("数据流 {} 的运行 {} 已取消", flowId, runId);
                return;
            } catch (Exception e) {
                String message = rootMessage(e);
                flows.finishNodeRun(nodeRunId, "FAILED", 0, 0, message, System.currentTimeMillis() - nodeStarted);
                flows.finishRun(runId, "FAILED", written, message, succeeded, System.currentTimeMillis() - started);
                flows.markFlow(flowId, "FAILED", written);
                log.warn("数据流 {} 的节点 {} 执行失败：{}", flowId, node.id(), message);
                return;
            }
        }

        flows.finishRun(runId, "SUCCEEDED", written, null, succeeded, System.currentTimeMillis() - started);
        flows.markFlow(flowId, "SUCCEEDED", written);
    }

    private int rowLimit(Map<String, Object> config) {
        Object raw = config == null ? null : config.get("limit");
        if (raw instanceof Number number && number.intValue() > 0) {
            return Math.min(number.intValue(), props.getMaxRowsPerNode());
        }
        return props.getMaxRowsPerNode();
    }

    private void finishCanceled(long runId, long flowId, long written, int succeeded, long started) {
        flows.finishRun(runId, "CANCELED", written, "运行已取消", succeeded, System.currentTimeMillis() - started);
        flows.markFlow(flowId, "CANCELED", written);
    }

    private record NodeResult(ReadResult read, long written, String note) {
    }

    /**
     * 执行上下文：一次运行里的「命名空间」。
     *
     * <p>子任务是在父运行里就地展开执行的，共用同一个 runId（临时表按 runId 清理），
     * 所以必须靠 {@code prefix} 把子流程的节点 id 隔开，否则父子两张图的 {@code n1} 会撞到同一张临时表。
     */
    private record Ctx(long runId, long scope, String prefix, int depth, Runnable checkpoint) {
        String key(String nodeId) {
            return prefix + nodeId;
        }

        Ctx child(String parentNodeId) {
            return new Ctx(runId, scope, prefix + parentNodeId + "/", depth + 1, checkpoint);
        }
    }

    /** 子任务失败：消息里要带上「哪条子流程的哪个节点」，所以单独一个类型，避免 rootMessage 把它剥掉。 */
    static class SubFlowFailure extends RuntimeException {
        SubFlowFailure(String message) {
            super(message);
        }
    }

    /**
     * 算子节点：按连线顺序取上游（双输入算子先连的为左、后连的为右）。
     *
     * <p>SQL 算子的输出列只能执行后从结果集元数据读，所以单独走 {@link DevTempTableStore#runSql}，
     * 不做静态列推导。
     */
    private NodeResult runOperator(DevNode node, DevGraph graph, Map<String, ReadResult> outputs,
                                   long scope, String prefix, int maxRows) {
        Map<String, Object> config = node.configOrEmpty();
        List<ReadResult> ups = upstreams(node, graph, outputs);
        ReadResult left = ups.get(0);
        ReadResult right = ups.size() > 1 ? ups.get(1) : null;
        String target = store.tableName(scope, prefix + node.id());
        store.drop(target);

        String operator = text(config.get("operator"));
        if ("SQL".equalsIgnoreCase(operator)) {
            String sql = text(config.get("sql"));
            if (sql == null) {
                throw new IllegalArgumentException("SQL 算子没有填写 SQL");
            }
            // 用视图把物理列名 C1..Cn 映射回业务列名，用户才能写 SELECT id 而不是 SELECT "C1"
            String view = target + "_V";
            store.createView(view, left.table(), left.columns());
            try {
                var result = store.runSql(target, sql.replace("{{input}}", view), maxRows, left.columns());
                return new NodeResult(new ReadResult(result.table(), result.rows(), result.columns()), 0, null);
            } finally {
                store.dropView(view);
            }
        }

        var plan = operators.plan(operator, config,
                new DevOperatorSql.Input(left.table(), left.columns()),
                right == null ? null : new DevOperatorSql.Input(right.table(), right.columns()));
        store.create(target, plan.columns());
        long rows = store.materialize(target, plan.columns(), plan.selectSql(), plan.params());
        return new NodeResult(new ReadResult(target, rows, plan.columns()), 0, null);
    }

    private NodeResult runNode(DevNode node, DevGraph graph, Map<String, ReadResult> outputs, Ctx ctx) {
        Map<String, Object> config = node.configOrEmpty();
        return switch (String.valueOf(node.type())) {
            case DevGraphValidator.TYPE_DB_INPUT -> {
                SourceConfig source = source(requiredId(config, "sourceId", node));
                // 同一个节点支持两种取数方式：选表 / 自定义 SQL
                if (DevGraphValidator.usesSql(config)) {
                    ReadResult result = reader.readSql(source, text(config.get("database")),
                            text(config.get("sql")), ctx.scope(), ctx.key(node.id()), rowLimit(config));
                    yield new NodeResult(result, 0, null);
                }
                String database = text(config.get("database"));
                String table = text(config.get("table"));
                List<String> columns = stringList(config.get("columns"));
                ReadResult result = reader.readTable(source, database, table, columns,
                        text(config.get("where")), ctx.scope(), ctx.key(node.id()), rowLimit(config));
                yield new NodeResult(result, 0, null);
            }
            case DevGraphValidator.TYPE_SQL_INPUT -> {
                SourceConfig source = source(requiredId(config, "sourceId", node));
                ReadResult result = reader.readSql(source, text(config.get("database")),
                        text(config.get("sql")), ctx.scope(), ctx.key(node.id()), rowLimit(config));
                yield new NodeResult(result, 0, null);
            }
            case DevGraphValidator.TYPE_OPERATOR -> runOperator(node, graph, outputs, ctx.scope(), ctx.prefix(),
                    props.getMaxRowsPerNode());
            case DevGraphValidator.TYPE_SUB_FLOW -> {
                long childId = requiredId(config, "flowId", node);
                // 上游是可选的：接了只当「前序节点都成功了」的屏障 + 数据透传，不参与子流程取数
                ReadResult upstream = subFlowUpstream(node, graph, outputs, ctx);
                ChildResult child = runSubFlow(childId, ctx.child(node.id()), node);
                yield new NodeResult(upstream, child.rows(), "子任务「" + child.name() + "」完成：" + child.rows() + " 行");
            }
            case DevGraphValidator.TYPE_DB_OUTPUT -> {
                ReadResult upstream = upstream(node, graph, outputs);
                TargetConfig target = target(requiredId(config, "targetId", node));
                String table = text(config.get("table"));
                var mode = switch (String.valueOf(config.getOrDefault("mode", "APPEND")).toUpperCase()) {
                    case "OVERWRITE" -> DevTargetWriter.WriteMode.OVERWRITE;
                    case "UPSERT" -> DevTargetWriter.WriteMode.UPSERT;
                    default -> DevTargetWriter.WriteMode.APPEND;
                };
                List<String> targetColumns = stringList(config.get("targetColumns"));
                List<String> keys = stringList(config.get("keyColumns"));
                // 高性能模式只是把批次调大、少提交几次；行数与列映射不变
                boolean fast = Boolean.TRUE.equals(config.get("highPerformance"));
                int batchSize = fast ? props.getBatchSize() * FAST_BATCH_FACTOR : props.getBatchSize();
                var options = new DevTargetWriter.WriteOptions(mode, targetColumns, keys,
                        text(config.get("preSql")), batchSize);
                var result = writer.write(target, table, options, upstream.columns(), upstream.table(),
                        ctx.checkpoint());
                yield new NodeResult(upstream, result.written(),
                        "写入 " + table + "：" + result.written() + " 行");
            }
            case DevGraphValidator.TYPE_DATASET_INPUT -> {
                long datasetId = requiredId(config, "datasetId", node);
                ReadResult result = datasetReader.read(datasetId, ctx.scope(), ctx.key(node.id()),
                        props.getMaxRowsPerNode());
                yield new NodeResult(result, 0, null);
            }
            case DevGraphValidator.TYPE_DATASET_OUTPUT -> {
                long datasetId = requiredId(config, "datasetId", node);
                ReadResult upstream = upstream(node, graph, outputs);
                long rows = datasetReader.write(datasetId, text(config.getOrDefault("mode", "OVERWRITE")), upstream);
                yield new NodeResult(upstream, rows, "写入数据集：" + rows + " 行");
            }
            default -> throw new IllegalArgumentException("未知节点类型：" + node.type());
        };
    }

    private record ChildResult(String name, long rows) {
    }

    /**
     * 就地执行被引用的数据流（子任务）。
     *
     * <p>共用父运行的 runId：临时表按 runId 统一清理，不会留下一堆只跑一半的中间表；
     * 节点 key 加 {@code <父节点id>/} 前缀，父子两张图里的 {@code n1} 才不会撞到同一张表。
     *
     * <p>子流程的每个节点都会写一条 {@code dev_node_run}，失败时能从运行详情直接看出是哪一步。
     *
     * <p>为什么不另起一次运行：子流程要等它跑完才能算链路完成，另起一次会多占一个并发许可，
     * 三层链路在 {@code max-concurrent-runs=2} 下会直接死锁。
     */
    private ChildResult runSubFlow(long flowId, Ctx ctx, DevNode subNode) {
        if (ctx.depth() > DevFlowChainGuard.MAX_DEPTH) {
            throw new SubFlowFailure("子任务「" + subNode.displayName() + "」嵌套超过 "
                    + DevFlowChainGuard.MAX_DEPTH + " 层");
        }
        DevFlow child = flows.flow(flowId);
        DevGraph graph = flows.parseGraph(child.graphJson());
        var report = validator.validate(graph, true);
        if (!report.valid()) {
            String detail = report.errors().stream()
                    .map(i -> (i.nodeKey() == null ? "" : i.nodeKey() + "：") + i.message())
                    .reduce((a, b) -> a + "；" + b).orElse("校验未通过");
            throw new SubFlowFailure("子任务「" + child.name() + "」配置不完整：" + detail);
        }
        Map<String, DevNode> byId = new HashMap<>();
        graph.nodes().forEach(node -> byId.put(node.id(), node));
        Map<String, ReadResult> outputs = new HashMap<>();
        long written = 0;
        for (String nodeId : report.order()) {
            DevNode node = byId.get(nodeId);
            if (node == null) {
                continue;
            }
            // 取消信号要传进子流程，否则点了取消，子流程还会继续往目标写
            ctx.checkpoint().run();
            long started = System.currentTimeMillis();
            String label = child.name() + " / " + node.displayName();
            long nodeRunId = flows.startNodeRun(ctx.runId(), subKey(ctx.key(node.id())), node.type(), label);
            try {
                NodeResult result = runNode(node, graph, outputs, ctx);
                outputs.put(node.id(), result.read());
                written += result.written();
                flows.finishNodeRun(nodeRunId, "SUCCEEDED", result.read().rows(), result.written(),
                        result.note(), System.currentTimeMillis() - started);
            } catch (RunCanceledException e) {
                flows.finishNodeRun(nodeRunId, "CANCELED", 0, 0, "运行已取消",
                        System.currentTimeMillis() - started);
                throw e;
            } catch (SubFlowFailure e) {
                flows.finishNodeRun(nodeRunId, "FAILED", 0, 0, e.getMessage(),
                        System.currentTimeMillis() - started);
                throw e;
            } catch (Exception e) {
                String message = rootMessage(e);
                flows.finishNodeRun(nodeRunId, "FAILED", 0, 0, message, System.currentTimeMillis() - started);
                // 父运行只看到「子任务」这一个节点，所以必须把子流程名和节点带上
                throw new SubFlowFailure("子任务「" + child.name() + "」的节点 " + node.id() + " 失败：" + message);
            }
        }
        return new ChildResult(child.name(), written);
    }

    /** {@code dev_node_run.node_key} 是 VARCHAR(64)，超长的 key 截断（表名用哈希，不受影响）。 */
    private static String subKey(String key) {
        return key.length() <= 64 ? key : key.substring(0, 64);
    }

    // -------------------------------------------------------------- preview

    /** 预览某个节点：只跑它的祖先子图，输入节点最多扫 previewScanRows 行。 */
    /** 按 id 预览：从库里读图，委托给下面的内存版本。 */
    public PreviewResult preview(long flowId, String nodeKey, int limit) {
        DevFlow flow = flows.flow(flowId);
        return preview(flows.parseGraph(flow.graphJson()), nodeKey, limit);
    }

    /**
     * 直接预览内存里的图，不读写 {@code dev_flow}。
     *
     * <p>编辑器里「点预览」不该顺手把草稿保存掉，所以前端把当前画布直接传进来。
     * 顺带让「还没保存过的新数据流」也能预览，不必先创建一条空流。
     *
     * <p>预览本身始终只读：输出节点跳过、子流程不展开，不写目标库。
     */
    public PreviewResult preview(DevGraph graph, String nodeKey, int limit) {
        long started = System.currentTimeMillis();
        // 预览固定最多 100 行：够看清数据形态，又不至于把大宽表整页渲染到抽屉里
        int safeLimit = Math.max(1, Math.min(limit, 100));
        DevNode target = graph.nodes().stream()
                .filter(n -> nodeKey.equals(n.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("节点 " + nodeKey + " 不存在"));

        List<String> order = ancestorsOf(graph, nodeKey);
        var report = validator.validate(graph, true);
        if (!report.valid()) {
            // 预览允许配置不完整，但拓扑必须成立，否则无法确定执行顺序
            boolean broken = report.errors().stream().anyMatch(i -> "cycle".equals(i.field()));
            if (broken) {
                throw new IllegalArgumentException("数据流存在环，无法预览");
            }
        }

        long scope = System.nanoTime();
        Map<String, ReadResult> outputs = new HashMap<>();
        Map<String, DevNode> byId = new HashMap<>();
        graph.nodes().forEach(n -> byId.put(n.id(), n));
        List<String> created = new ArrayList<>();

        try {
            for (String id : order) {
                DevNode node = byId.get(id);
                if (node == null) {
                    continue;
                }
                if (DevGraphValidator.TYPE_DB_OUTPUT.equals(node.type())
                        || DevGraphValidator.TYPE_DATASET_OUTPUT.equals(node.type())) {
                    // 输出节点在预览里绝不落库：预览必须是只读的
                    continue;
                }
                NodeResult result = runNodePreview(node, graph, outputs, scope, "");
                outputs.put(id, result.read());
                created.add(result.read().table());
            }

            // 子任务节点在预览里不展开：预览必须只读，而子流程会真的往目标写
            if (DevGraphValidator.TYPE_SUB_FLOW.equals(target.type())) {
                String upstreamNodeId = firstUpstreamId(target, graph);
                ReadResult upstream = upstreamNodeId == null ? null : outputs.get(upstreamNodeId);
                // 上游也是子任务时拿到的是「空占位」（没有列、也没有物理表），不能拿去查
                if (upstream == null || upstream.columns().isEmpty()) {
                    // 没接上游是合法的：子任务内部自带完整的取数，预览不跑它罢了
                    return new PreviewResult(List.of(), List.of(), false,
                            System.currentTimeMillis() - started, 0,
                            "子任务预览不会触发子流程；它内部自带完整流程，点「运行」才会执行");
                }
                var rows = store.preview(upstream.table(), safeLimit);
                return new PreviewResult(rows.columns(), rows.rows(), rows.truncated(),
                        System.currentTimeMillis() - started, upstream.rows(),
                        "子任务预览只展示上游数据，不会触发子流程运行");
            }

            if (DevGraphValidator.TYPE_DB_OUTPUT.equals(target.type())
                    || DevGraphValidator.TYPE_DATASET_OUTPUT.equals(target.type())) {
                ReadResult upstream = outputs.get(upstreamId(target, graph));
                if (upstream == null || upstream.columns().isEmpty()) {
                    throw new IllegalArgumentException("输出节点没有可预览的上游数据");
                }
                var rows = store.preview(upstream.table(), safeLimit);
                String note = DevGraphValidator.TYPE_DATASET_OUTPUT.equals(target.type())
                        ? "数据集输出预览不会写入数据集；数据集 ID：" + text(target.configOrEmpty().get("datasetId"))
                        + "，模式：" + text(target.configOrEmpty().getOrDefault("mode", "OVERWRITE"))
                        : "输出节点预览不会写入目标库；目标：" + text(target.configOrEmpty().get("table"))
                        + "，模式：" + text(target.configOrEmpty().getOrDefault("mode", "APPEND"));
                return new PreviewResult(rows.columns(), rows.rows(), rows.truncated(),
                        System.currentTimeMillis() - started, upstream.rows(), note);
            }

            ReadResult self = outputs.get(nodeKey);
            if (self == null) {
                throw new IllegalArgumentException("节点 " + nodeKey + " 没有产出");
            }
            var rows = store.preview(self.table(), safeLimit);
            return new PreviewResult(rows.columns(), rows.rows(), rows.truncated(),
                    System.currentTimeMillis() - started, self.rows(), null);
        } finally {
            created.forEach(store::drop);
        }
    }

    private NodeResult runNodePreview(DevNode node, DevGraph graph, Map<String, ReadResult> outputs, long scope,
                                      String prefix) {
        int scan = Math.max(1, props.getPreviewScanRows());
        Map<String, Object> config = node.configOrEmpty();
        String key = prefix + node.id();
        return switch (String.valueOf(node.type())) {
            case DevGraphValidator.TYPE_DB_INPUT -> {
                SourceConfig source = source(requiredId(config, "sourceId", node));
                if (DevGraphValidator.usesSql(config)) {
                    yield new NodeResult(reader.readSql(source, text(config.get("database")),
                            text(config.get("sql")), scope, key, scan), 0, null);
                }
                yield new NodeResult(reader.readTable(source, text(config.get("database")),
                        text(config.get("table")), stringList(config.get("columns")),
                        text(config.get("where")), scope, key, scan), 0, null);
            }
            case DevGraphValidator.TYPE_SQL_INPUT -> {
                SourceConfig source = source(requiredId(config, "sourceId", node));
                yield new NodeResult(reader.readSql(source, text(config.get("database")),
                        text(config.get("sql")), scope, key, scan), 0, null);
            }
            case DevGraphValidator.TYPE_OPERATOR -> runOperator(node, graph, outputs, scope, prefix, scan);
            case DevGraphValidator.TYPE_DATASET_INPUT -> {
                long datasetId = requiredId(config, "datasetId", node);
                yield new NodeResult(datasetReader.read(datasetId, scope, key, scan), 0, null);
            }
            // 子任务在预览里不展开（预览必须只读），但要把上游数据透传下去：
            // 子任务可以继续接下游节点，透传才能正常预览它后面的节点
            case DevGraphValidator.TYPE_SUB_FLOW -> {
                ReadResult pass = null;
                for (var edge : graph.edges()) {
                    if (node.id().equals(edge.to())) {
                        pass = outputs.get(edge.from());
                        if (pass != null) {
                            break;
                        }
                    }
                }
                yield pass != null
                        ? new NodeResult(pass, 0, "子任务预览不会触发子流程")
                        : new NodeResult(new ReadResult(store.tableName(scope, key), 0, List.of()), 0,
                                "子任务预览不会触发子流程；它没有可透传的上游数据");
            }
            default -> new NodeResult(new ReadResult(store.tableName(scope, key), 0, List.of()), 0, null);
        };
    }

    /** 祖先子图的拓扑序（含自身）。 */
    private List<String> ancestorsOf(DevGraph graph, String nodeKey) {
        Set<String> needed = new LinkedHashSet<>();
        collect(graph, nodeKey, needed);
        Set<String> ids = new LinkedHashSet<>();
        graph.nodes().stream().filter(n -> needed.contains(n.id())).forEach(n -> ids.add(n.id()));
        var edges = graph.edges().stream()
                .filter(e -> needed.contains(e.from()) && needed.contains(e.to()))
                .toList();
        List<String> order = validator.topologicalOrder(ids, edges);
        if (order.size() != ids.size()) {
            throw new IllegalArgumentException("数据流存在环，无法预览");
        }
        return order;
    }

    private void collect(DevGraph graph, String id, Set<String> acc) {
        if (!acc.add(id)) {
            return;
        }
        for (var edge : graph.edges()) {
            if (id.equals(edge.to())) {
                collect(graph, edge.from(), acc);
            }
        }
    }

    private String upstreamId(DevNode node, DevGraph graph) {
        String id = firstUpstreamId(node, graph);
        if (id == null) {
            throw new IllegalArgumentException("节点 " + node.id() + " 没有上游");
        }
        return id;
    }

    /** 第一条入边的来源；子任务可以没有上游，所以这里返回 null 而不是抛错。 */
    private String firstUpstreamId(DevNode node, DevGraph graph) {
        return graph.edges().stream()
                .filter(e -> node.id().equals(e.to()))
                .map(e -> e.from())
                .findFirst()
                .orElse(null);
    }

    private ReadResult upstream(DevNode node, DevGraph graph, Map<String, ReadResult> outputs) {
        return upstreams(node, graph, outputs).get(0);
    }

    /**
     * 子任务节点的上游产出：可选。
     *
     * <p>子任务内部是一条完整的数据流，不接上游也能跑。此时返回一张空结果占位，
     * 运行记录里的行数统计才不会因为「没上游」而抛错；结构校验已经拦住「无上游却接了下游」的配置。
     */
    private ReadResult subFlowUpstream(DevNode node, DevGraph graph, Map<String, ReadResult> outputs, Ctx ctx) {
        for (var edge : graph.edges()) {
            if (node.id().equals(edge.to())) {
                ReadResult result = outputs.get(edge.from());
                if (result != null) {
                    return result;
                }
            }
        }
        return new ReadResult(store.tableName(ctx.scope(), ctx.key(node.id())), 0, List.of());
    }

    /** 按 {@code graph.edges()} 的顺序返回全部上游产出；双输入算子靠这个顺序区分左、右。 */
    private List<ReadResult> upstreams(DevNode node, DevGraph graph, Map<String, ReadResult> outputs) {
        List<String> ids = graph.edges().stream()
                .filter(edge -> node.id().equals(edge.to()))
                .map(edge -> edge.from())
                .toList();
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("节点 " + node.id() + " 没有上游");
        }
        List<ReadResult> results = new ArrayList<>();
        for (String id : ids) {
            ReadResult result = outputs.get(id);
            if (result == null) {
                throw new IllegalStateException("节点 " + node.id() + " 的上游 " + id + " 还没有产出");
            }
            results.add(result);
        }
        return results;
    }

    // ------------------------------------------------------------- helpers

    private SourceConfig source(long id) {
        SourceConfig source = configs.source(id, true);
        if (source == null) {
            throw new IllegalArgumentException("源连接 " + id + " 不存在");
        }
        return source;
    }

    private TargetConfig target(long id) {
        TargetConfig target = configs.target(id, true);
        if (target == null) {
            throw new IllegalArgumentException("目标连接 " + id + " 不存在");
        }
        return target;
    }

    private static long requiredId(Map<String, Object> config, String field, DevNode node) {
        Object value = config.get(field);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("节点 " + node.id() + " 的 " + field + " 不是有效 ID");
            }
        }
        throw new IllegalArgumentException("节点 " + node.id() + " 缺少 " + field);
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                String text = text(item);
                if (text != null) {
                    result.add(text);
                }
            }
            return result;
        }
        return List.of();
    }

    private static String rootMessage(Throwable error) {
        // 子任务的消息里已经带上了「哪条子流程的哪个节点」，再剥到根因反而丢掉定位信息
        if (error instanceof SubFlowFailure) {
            return error.getMessage();
        }
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
    }
}
