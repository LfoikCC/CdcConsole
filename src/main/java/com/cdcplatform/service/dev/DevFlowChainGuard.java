package com.cdcplatform.service.dev;

import com.cdcplatform.model.dev.DevFlow;
import com.cdcplatform.model.dev.DevGraph;
import com.cdcplatform.model.dev.DevGraph.DevNode;
import com.cdcplatform.repository.DevFlowRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

/**
 * 子任务链的守卫：沿 {@code SUB_FLOW} 引用做深度优先，提前拦下三类跑不通的配置。
 *
 * <ul>
 *   <li><b>成环</b>：A 调 B、B 调 A，运行时会无限递归；</li>
 *   <li><b>引用不存在的流</b>：删了被引用的数据流之后，上游那条每次跑都会失败；</li>
 *   <li><b>嵌套太深</b>：超过 {@link #MAX_DEPTH} 层直接拒绝，避免一次运行磨半天。</li>
 * </ul>
 *
 * <p>结构校验（{@link DevGraphValidator}）不碰数据库，只保证单张图自洽；跨数据流的引用关系必须
 * 放到这里查，因为只有它有 {@link DevFlowRepository}。
 */
@Service
public class DevFlowChainGuard {

    /** 子任务最多嵌套几层。5 层已经够表达「贴源 → 明细 → 汇总 → 应用 → 推送」。 */
    public static final int MAX_DEPTH = 5;

    private final DevFlowRepository flows;

    public DevFlowChainGuard(DevFlowRepository flows) {
        this.flows = flows;
    }

    /**
     * 检查一张图里的子任务引用。
     *
     * @param rootFlowId 当前数据流的 id；新建时传 null（无法判断「引用了自己」，但保存后运行会拦）
     * @return 问题描述；空列表表示没问题
     */
    public List<String> problems(Long rootFlowId, DevGraph graph) {
        List<String> problems = new ArrayList<>();
        Deque<Long> path = new ArrayDeque<>();
        if (rootFlowId != null) {
            path.addLast(rootFlowId);
        }
        walk(graph, path, 1, problems);
        return problems;
    }

    /** 运行前调用：有问题直接抛 {@link IllegalArgumentException}（→ 400，调度器会记进 schedule_error）。 */
    public void requireValid(long rootFlowId, DevGraph graph) {
        List<String> problems = problems(rootFlowId, graph);
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("；", problems));
        }
    }

    private void walk(DevGraph graph, Deque<Long> path, int depth, List<String> problems) {
        if (graph == null) {
            return;
        }
        for (DevNode node : graph.nodes()) {
            if (!DevGraphValidator.TYPE_SUB_FLOW.equals(node.type())) {
                continue;
            }
            Long ref = asLong(node.configOrEmpty().get("flowId"));
            if (ref == null) {
                // 没配置的节点结构校验已经报过，这里不重复
                continue;
            }
            String label = node.name() == null || node.name().isBlank() ? node.id() : node.name();
            Long repeated = path.stream().filter(id -> id.equals(ref)).findFirst().orElse(null);
            if (repeated != null) {
                problems.add("子任务「" + label + "」形成循环引用：" + chainText(path, ref));
                continue;
            }
            if (depth >= MAX_DEPTH) {
                problems.add("子任务嵌套超过 " + MAX_DEPTH + " 层（在「" + label + "」处）");
                continue;
            }
            DevFlow child;
            try {
                child = flows.flow(ref);
            } catch (IllegalArgumentException e) {
                problems.add("子任务「" + label + "」引用的数据流 #" + ref + " 不存在");
                continue;
            }
            DevGraph childGraph;
            try {
                childGraph = flows.parseGraph(child.graphJson());
            } catch (IllegalArgumentException e) {
                problems.add("子任务「" + label + "」引用的数据流「" + child.name() + "」图定义损坏：" + e.getMessage());
                continue;
            }
            path.addLast(ref);
            walk(childGraph, path, depth + 1, problems);
            path.removeLast();
        }
    }

    private static String chainText(Deque<Long> path, Long repeated) {
        List<String> ids = new ArrayList<>();
        boolean started = false;
        for (Long id : path) {
            if (!started && id.equals(repeated)) {
                started = true;
            }
            if (started) {
                ids.add("#" + id);
            }
        }
        ids.add("#" + repeated);
        return String.join(" → ", ids);
    }

    private static Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** 取一张图里所有的子任务引用，供前端/诊断使用。 */
    public Map<String, Object> describe(DevGraph graph) {
        List<Long> ids = new ArrayList<>();
        if (graph != null) {
            for (DevNode node : graph.nodes()) {
                if (DevGraphValidator.TYPE_SUB_FLOW.equals(node.type())) {
                    Long ref = asLong(node.configOrEmpty().get("flowId"));
                    if (ref != null) {
                        ids.add(ref);
                    }
                }
            }
        }
        return Map.of("references", ids, "maxDepth", MAX_DEPTH);
    }
}
