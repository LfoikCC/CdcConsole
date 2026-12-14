package com.cdcplatform.service.agent;

import com.cdcplatform.service.bi.BiDashboardService;
import com.cdcplatform.service.bi.BiQueryService;
import com.cdcplatform.service.bi.BiQueryBuilder;
import com.cdcplatform.service.dataset.DatasetService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.cdcplatform.model.agent.AgentProposal;
import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.service.bi.BiCardLayout;
import com.cdcplatform.service.bi.BiCardRules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 智能体可调用的应用内工具：从当前看板按需取数。
 *
 * <p>工具在进程内直调 service，不暴露新写接口；dashboardId 由服务端上下文注入，
 * 模型不能自己伪造。每次调用都记审计日志。
 */
@Component
public class AgentToolRegistry {
    private static final Logger log = LoggerFactory.getLogger(AgentToolRegistry.class);
    private static final int MAX_ROWS = 20;

    private final BiDashboardService dashboards;
    private final BiQueryService queries;
    private final DatasetService datasets;
    private final AgentSearchService search;
    private final AgentProposalService proposals;
    private final AgentDevTools devTools;
    private final ObjectMapper json;

    public AgentToolRegistry(BiDashboardService dashboards, BiQueryService queries,
                             DatasetService datasets, AgentSearchService search,
                             AgentProposalService proposals, AgentDevTools devTools,
                             ObjectMapper json) {
        this.dashboards = dashboards;
        this.queries = queries;
        this.datasets = datasets;
        this.search = search;
        this.proposals = proposals;
        this.devTools = devTools;
        this.json = json;
    }

    /** 工具性质：只读查询，或产出待确认的写提案。 */
    public enum ToolKind { READ, PROPOSAL }

    /**
     * @param role   当前登录用户角色，由服务端注入；写权限只认它，不认前端传的 mode。
     * @param flowId 正在编辑的数据流 ID（ETL 编辑页传入），用于让模型直接定位当前流。
     */
    public record AgentContext(long ownerId, Long dashboardId, String mode, boolean allowSearch,
                               long assistantId, long conversationId, String role, String username,
                               Long flowId) {
        public AgentContext(long ownerId, Long dashboardId, String mode) {
            this(ownerId, dashboardId, mode, false, 0L, 0L, null, null, null);
        }
        public AgentContext(long ownerId, Long dashboardId, String mode, boolean allowSearch) {
            this(ownerId, dashboardId, mode, allowSearch, 0L, 0L, null, null, null);
        }
        public AgentContext(long ownerId, Long dashboardId, String mode, boolean allowSearch,
                            long assistantId) {
            this(ownerId, dashboardId, mode, allowSearch, assistantId, 0L, null, null, null);
        }
        public AgentContext(long ownerId, Long dashboardId, String mode, boolean allowSearch,
                            long assistantId, String role, String username) {
            this(ownerId, dashboardId, mode, allowSearch, assistantId, 0L, role, username, null);
        }
        /** 不涉及数据流上下文时的完整构造：flowId 留空。 */
        public AgentContext(long ownerId, Long dashboardId, String mode, boolean allowSearch,
                            long assistantId, long conversationId, String role, String username) {
            this(ownerId, dashboardId, mode, allowSearch, assistantId, conversationId, role, username, null);
        }
        /** 生成前补上 assistantId，用于把 MCP 按需搜索的结果关联回这条消息。 */
        public AgentContext withAssistant(long id) {
            return new AgentContext(ownerId, dashboardId, mode, allowSearch, id, conversationId, role, username, flowId);
        }
        public AgentContext withRole(String role, String username) {
            return new AgentContext(ownerId, dashboardId, mode, allowSearch, assistantId,
                    conversationId, role, username, flowId);
        }
        public boolean hasDashboard() { return dashboardId != null && dashboardId > 0; }
        public boolean hasFlow() { return flowId != null && flowId > 0; }
        public boolean editing() { return "edit".equals(mode); }
        /** 看板写：管理员且当前在编辑页。发布页不能改结构。 */
        public boolean canWriteDashboard() { return "ADMIN".equals(role) && hasDashboard() && editing(); }
        /** 新建看板：管理员即可，不要求当前已在某个看板里（通用会话也能新建）。 */
        public boolean canCreateDashboard() { return "ADMIN".equals(role); }
        /** ETL 写：管理员。 */
        public boolean canWriteDev() { return "ADMIN".equals(role); }
    }

    /**
     * 工具执行结果。READ 只带 content；PROPOSAL 额外带提案 id、是否需要确认、以及给 UI 的预览
     * （预览不进模型上下文，避免撑爆 token）。
     */
    public record ToolResult(String content, int rowCount, String error,
                             ToolKind kind, Long proposalId, boolean needsConfirm,
                             Map<String, Object> preview) {
        public ToolResult(String content, int rowCount, String error) {
            this(content, rowCount, error, ToolKind.READ, null, false, null);
        }
        static ToolResult ok(String content, int rows) { return new ToolResult(content, rows, null); }
        static ToolResult fail(String message) { return new ToolResult("{\"error\":" + quote(message) + "}", 0, message); }
        static ToolResult proposal(String content, long proposalId, Map<String, Object> preview) {
            return new ToolResult(content, 0, null, ToolKind.PROPOSAL, proposalId, true, preview);
        }
        private static String quote(String text) {
            if (text == null) return "\"\"";
            return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\"";
        }
    }

    /** 工具元数据：MCP 的 readOnlyHint、CLI 的工具白名单、写工具限流都看它。 */
    public record ToolMeta(String name, ToolKind kind) { }

    private static final Map<String, ToolMeta> META = Map.of(
            "web_search", new ToolMeta("web_search", ToolKind.READ),
            "get_dashboard_context", new ToolMeta("get_dashboard_context", ToolKind.READ),
            "query_card_data", new ToolMeta("query_card_data", ToolKind.READ),
            "aggregate_card_data", new ToolMeta("aggregate_card_data", ToolKind.READ),
            "list_datasets", new ToolMeta("list_datasets", ToolKind.READ),
            "describe_dataset", new ToolMeta("describe_dataset", ToolKind.READ),
            "preview_dashboard_card", new ToolMeta("preview_dashboard_card", ToolKind.READ),
            "propose_add_card", new ToolMeta("propose_add_card", ToolKind.PROPOSAL),
            "propose_update_card", new ToolMeta("propose_update_card", ToolKind.PROPOSAL),
            "propose_create_dashboard", new ToolMeta("propose_create_dashboard", ToolKind.PROPOSAL));

    /** 未知工具按只读处理，避免误判成写。 */
    public static ToolKind kindOf(String name) {
        ToolMeta meta = META.get(name);
        return meta == null ? ToolKind.READ : meta.kind();
    }

    /** OpenAI tools 数组：schema 用 Map 手写，避免额外依赖。 */
    public List<Map<String, Object>> specs() { return specs(false, false); }

    public List<Map<String, Object>> specs(boolean allowSearch) { return specs(allowSearch, false); }

    /** 按上下文决定工具清单：搜索开关、看板写权限、新建看板权限、ETL 写权限。 */
    public List<Map<String, Object>> specs(AgentContext ctx) {
        boolean hasDashboard = ctx != null && ctx.hasDashboard();
        List<Map<String, Object>> tools = new ArrayList<>(specs(
                ctx != null && ctx.allowSearch(),
                ctx != null && ctx.canWriteDashboard(),
                ctx != null && ctx.canCreateDashboard()));
        // 已经在某个看板里时，模型最容易犯的错就是"另起一个看板"。
        // 工具描述是模型最直接读到的指令，这里就地把默认行为讲清楚。
        if (hasDashboard) {
            for (Map<String, Object> item : tools) {
                Object fn = item.get("function");
                if (fn instanceof Map<?, ?> function
                        && "propose_create_dashboard".equals(function.get("name"))) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mutable = (Map<String, Object>) function;
                    mutable.put("description", "新建一个**独立**看板。仅在用户明确说「新建看板 / 另建一个看板 / 不要动当前看板」"
                            + "或当前没有打开任何看板时使用。当前已经在看板「" + ctx.dashboardId()
                            + "」的编辑页，用户说「设计一版看板 / 加几张图」时请用 propose_add_card 加到当前看板。");
                }
            }
        }
        tools.addAll(devTools.specs(ctx != null && ctx.canWriteDev()));
        return tools;
    }

    /**
     * @param allowSearch 是否提供联网搜索
     * @param canWrite    是否提供看板写工具（只生成提案，不直接写库）
     */
    public List<Map<String, Object>> specs(boolean allowSearch, boolean canWrite) {
        return specs(allowSearch, canWrite, canWrite);
    }

    /**
     * @param allowSearch 是否提供联网搜索
     * @param canWriteCard 是否提供"改当前看板"的工具（加卡/改卡）
     * @param canCreate    是否提供"新建看板"的工具
     */
    public List<Map<String, Object>> specs(boolean allowSearch, boolean canWriteCard, boolean canCreate) {
        List<Map<String, Object>> tools = new ArrayList<>();
        if (allowSearch) {
            tools.add(tool("web_search",
                    "联网搜索网页。当用户问到实时信息、外部知识、当前事件、或本系统数据之外的资料时调用；"
                            + "返回标题、链接与摘要。问纯看板数据时不需要调用。",
                    Map.of("type", "object",
                            "properties", Map.of("query", Map.of("type", "string",
                                    "description", "搜索关键词，尽量具体")),
                            "required", List.of("query"))));
        }
        tools.add(tool("get_dashboard_context", "获取当前数据看板的名称、页面模式与卡片清单（含每张卡的 ID、标题、类型、数据集 ID）。先调这个了解看板结构。",
                Map.of("type", "object", "properties", Map.of(), "required", List.of())));
        tools.add(tool("query_card_data", "按卡片 ID 取看板中某张卡片的数据行，最多 20 行。返回列名、数据行、总数与是否截断。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "cardId", Map.of("type", "integer", "description", "卡片 ID，从 get_dashboard_context 获取"),
                                "limit", Map.of("type", "integer", "description", "返回行数，1-20，默认 20")),
                        "required", List.of("cardId"))));
        tools.add(tool("aggregate_card_data",
                "对某张卡片的数据集做聚合查询（类似 SQL 的 SUM/COUNT/AVG + GROUP BY + WHERE），返回全量汇总结果。计算总数、汇总、分组统计时必须用这个工具，不要用 query_card_data 逐行相加。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "cardId", Map.of("type", "integer", "description", "卡片 ID，从 get_dashboard_context 获取"),
                                "dimensions", Map.of("type", "array", "description", "分组列数组，如 [{\"column\":\"日期\"}]；只要总数就留空",
                                        "items", Map.of("type", "object")),
                                "metrics", Map.of("type", "array", "description", "聚合列数组，如 [{\"column\":\"金额\",\"agg\":\"SUM\"}]；agg 支持 SUM/COUNT/COUNT_DISTINCT/AVG/MIN/MAX",
                                        "items", Map.of("type", "object")),
                                "filters", Map.of("type", "array", "description", "筛选条件数组，如 [{\"column\":\"日期\",\"op\":\"=\",\"value\":\"2026-05-31\"}]；op 支持 = <> > >= < <= LIKE IN BETWEEN IS NULL",
                                        "items", Map.of("type", "object")),
                                "limit", Map.of("type", "integer", "description", "最多返回多少组，默认 200")),
                        "required", List.of("cardId"))));
        tools.add(tool("list_datasets",
                "列出可用的数据集（id、名称、类型、行数、列数）。不知道有哪些数据集时先调这个。",
                Map.of("type", "object", "properties", Map.of(), "required", List.of())));
        tools.add(tool("describe_dataset",
                "查看数据集的字段定义与推荐用法（每列展示名、类型、是维度还是度量、推荐聚合），以及样例行。"
                        + "生成卡片前先调这个，不要凭猜列名。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "datasetId", Map.of("type", "integer", "description", "数据集 ID，从 list_datasets 获取")),
                        "required", List.of("datasetId"))));
        tools.add(tool("preview_dashboard_card",
                "用给定配置试算卡片数据（不保存），返回前几行与总行数。生成卡片前用它验证字段与聚合是否正确。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "datasetId", Map.of("type", "integer", "description", "数据集 ID"),
                                "config", Map.of("type", "object",
                                        "description", "卡片配置：dimensions/metrics/filters/sort/limit"),
                                "limit", Map.of("type", "integer", "description", "返回行数，1-50，默认 10")),
                        "required", List.of("datasetId", "config"))));
        if (canWriteCard) {
            tools.add(tool("propose_add_card",
                    "为当前看板新增卡片。只生成待确认的方案，不会立即保存；用户确认后才落库。"
                            + "生成前先用 describe_dataset 确认字段、用 preview_dashboard_card 试算（挑 1-2 张代表性的即可）。"
                            + "卡片里不要写日期等值条件（会把数据砍到只剩当天），日期范围交给 dashboardFilters。"
                            + "位置由系统自动排布，不需要传 layout。",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "cards", Map.of("type", "array",
                                            "description", "卡片数组，1-8 张。每项含 type/title/datasetId/config",
                                            "items", Map.of("type", "object")),
                                    "dashboardFilters", Map.of("type", "array",
                                            "description", "看板顶部筛选器，2-4 个关键字段（日期、工厂、仓库等）。"
                                                    + "每项 {datasetId, column, name, type}，type 取 select 或 date；"
                                                    + "值留空表示默认不过滤，用户自己在页面顶部选。",
                                            "items", Map.of("type", "object")),
                                    "note", Map.of("type", "string", "description", "给用户看的一句话说明")),
                            "required", List.of("cards"))));
            tools.add(tool("propose_update_card",
                    "修改当前看板里已有的一张卡片。config 整体替换，不做合并。只生成待确认方案。",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "cardId", Map.of("type", "integer", "description", "要修改的卡片 ID"),
                                    "card", Map.of("type", "object", "description", "新的卡片定义：type/title/datasetId/config"),
                                    "note", Map.of("type", "string", "description", "给用户看的一句话说明")),
                            "required", List.of("cardId", "card"))));
        }
        if (canCreate) {
            tools.add(tool("propose_create_dashboard",
                    "新建一个独立的数据看板并生成其卡片。只生成待确认方案，不会立即创建。"
                            + "同时生成看板顶部筛选器（dashboardFilters），用户可以直接在页面上调。"
                            + "位置由系统自动排布，不需要传 layout。",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "name", Map.of("type", "string", "description", "看板名称"),
                                    "description", Map.of("type", "string", "description", "看板说明"),
                                    "folderId", Map.of("type", "integer", "description", "所属文件夹 ID，可留空"),
                                    "cards", Map.of("type", "array", "description", "卡片数组，0-8 张",
                                            "items", Map.of("type", "object")),
                                    "dashboardFilters", Map.of("type", "array",
                                            "description", "看板顶部筛选器，2-4 个关键字段（日期、工厂、仓库等）。"
                                                    + "每项 {datasetId, column, name, type}，type 取 select 或 date；"
                                                    + "值留空表示默认不过滤，用户自己在页面顶部选。",
                                            "items", Map.of("type", "object"))),
                            "required", List.of("name"))));
        }
        return tools;
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> parameters) {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", name);
        function.put("description", description);
        function.put("parameters", parameters);
        return Map.of("type", "function", "function", function);
    }

    /** 执行工具；任何异常都转成 ToolResult.error，让模型能自行恢复而不是中断对话。 */
    public ToolResult execute(String name, JsonNode args, AgentContext ctx) {
        log.info("agent tool owner={} dashboard={} tool={}", ctx.ownerId(), ctx.dashboardId(), name);
        try {
            if (AgentDevTools.handles(name)) return devTools.execute(name, args, ctx);
            return switch (name == null ? "" : name) {
                case "web_search" -> webSearch(args, ctx);
                case "get_dashboard_context" -> dashboardContext(ctx);
                case "query_card_data" -> cardData(args, ctx);
                case "aggregate_card_data" -> aggregateData(args, ctx);
                case "list_datasets" -> datasetList();
                case "describe_dataset" -> describeDataset(args);
                case "preview_dashboard_card" -> previewCard(args);
                case "propose_add_card" -> proposeAddCard(args, ctx);
                case "propose_update_card" -> proposeUpdateCard(args, ctx);
                case "propose_create_dashboard" -> proposeCreateDashboard(args, ctx);
                default -> ToolResult.fail("未知工具：" + name);
            };
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("agent tool failed owner={} tool={}: {}", ctx.ownerId(), name, message);
            return ToolResult.fail(message.length() > 300 ? message.substring(0, 300) : message);
        }
    }

    /** 按需联网搜索；开关没开时拒绝，避免模型绕过用户设置。 */
    private ToolResult webSearch(JsonNode args, AgentContext ctx) {
        if (!ctx.allowSearch()) return ToolResult.fail("本次对话未开启联网搜索");
        if (args == null || !args.has("query")) return ToolResult.fail("缺少 query 参数");
        String query = args.get("query").asText("").trim();
        if (query.isEmpty()) return ToolResult.fail("搜索关键词不能为空");
        var outcome = search.searchWithStatus(query);
        if (outcome.results().isEmpty()) {
            return ToolResult.ok("{\"results\":[],\"note\":\"未搜到相关网页，请基于已有知识回答，不要编造链接\"}", 0);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("query", query);
        result.put("results", outcome.results().stream().map(item -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("title", item.title());
            row.put("url", item.url());
            row.put("snippet", item.snippet());
            return row;
        }).toList());
        log.info("agent web_search owner={} query={} hits={}", ctx.ownerId(), query, outcome.results().size());
        return ToolResult.ok(write(result), outcome.results().size());
    }

    private ToolResult dashboardContext(AgentContext ctx) {
        if (!ctx.hasDashboard()) return ToolResult.fail("当前页面没有打开数据看板，无法获取看板上下文");
        var detail = dashboards.detail(ctx.dashboardId(), false, !ctx.editing());
        List<Map<String, Object>> cards = new ArrayList<>();
        Map<Long, List<String>> columnCache = new java.util.HashMap<>();
        for (BiCard card : detail.cards()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("cardId", card.id());
            row.put("title", card.title());
            row.put("type", card.type());
            row.put("datasetId", card.datasetId());
            Long datasetId = card.datasetId();
            if (datasetId != null) {
                List<String> names = columnCache.computeIfAbsent(datasetId, id -> {
                    try {
                        return datasets.detail(id).columns().stream()
                                .map(column -> (String) column.name()).toList();
                    } catch (Exception e) { return List.of(); }
                });
                row.put("columns", names);
            }
            cards.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dashboardId", ctx.dashboardId());
        result.put("mode", ctx.editing() ? "edit" : "view");
        result.put("title", detail.dashboard().name());
        result.put("cards", cards);
        return ToolResult.ok(write(result), 0);
    }

    private ToolResult cardData(JsonNode args, AgentContext ctx) {
        if (!ctx.hasDashboard()) return ToolResult.fail("当前页面没有打开数据看板，无法查询卡片数据");
        if (args == null || !args.has("cardId")) return ToolResult.fail("缺少 cardId 参数");
        long cardId = args.get("cardId").asLong();
        int limit = args.has("limit") ? Math.max(1, Math.min(MAX_ROWS, args.get("limit").asInt())) : MAX_ROWS;
        var data = dashboards.cardRows(ctx.dashboardId(), cardId, false, !ctx.editing(), null, 0, limit);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cardId", data.cardId());
        result.put("ok", data.ok());
        result.put("columns", data.columns());
        result.put("rows", data.rows());
        result.put("total", data.total());
        result.put("truncated", data.truncated());
        result.put("error", data.error());
        log.info("agent tool owner={} dashboard={} card={} rows={}", ctx.ownerId(), ctx.dashboardId(), cardId, data.rows().size());
        return ToolResult.ok(write(result), data.rows().size());
    }

    /**
     * 聚合查询：把模型给的 dimensions / metrics / filters 交给 CardConfig 编译成真正的 SQL，
     * 由 H2 在数据库侧 SUM/GROUP BY，不再逐行取回。
     */
    private ToolResult aggregateData(JsonNode args, AgentContext ctx) {
        if (!ctx.hasDashboard()) return ToolResult.fail("当前页面没有打开数据看板，无法聚合查询");
        if (args == null || !args.has("cardId")) return ToolResult.fail("缺少 cardId 参数");
        long cardId = args.get("cardId").asLong();
        var detail = dashboards.detail(ctx.dashboardId(), false, !ctx.editing());
        BiCard card = detail.cards().stream()
                .filter(item -> item.id() != null && item.id() == cardId)
                .findFirst().orElse(null);
        if (card == null) return ToolResult.fail("卡片不存在：" + cardId);
        if (card.datasetId() == null) return ToolResult.fail("该卡片没有关联数据集");

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("dimensions", toList(args.get("dimensions")));
        config.put("metrics", toList(args.get("metrics")));
        config.put("filters", toList(args.get("filters")));
        int limit = args.has("limit") ? Math.max(1, Math.min(200, args.get("limit").asInt())) : 200;
        config.put("limit", limit);
        config.put("sort", Map.of("by", "none", "index", 0, "dir", "desc"));

        BiQueryBuilder.CardConfig parsed = BiQueryBuilder.CardConfig.parse(config);
        if (parsed.metrics().isEmpty()) {
            return ToolResult.fail("缺少 metrics 聚合列，例如 {\"column\":\"金额\",\"agg\":\"SUM\"}");
        }
        var result = queries.query(card.datasetId(), parsed);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cardId", cardId);
        out.put("datasetId", card.datasetId());
        out.put("columns", result.columns());
        out.put("rows", result.rows());
        out.put("truncated", result.truncated());
        out.put("note", "这是数据库侧聚合后的结果，行数为分组数，不是明细行数");
        log.info("agent aggregate owner={} dashboard={} card={} dataset={} rows={}",
                ctx.ownerId(), ctx.dashboardId(), cardId, card.datasetId(), result.rows().size());
        return ToolResult.ok(write(out), result.rows().size());
    }

    private static List<Map<String, Object>> toList(JsonNode node) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (node == null || !node.isArray()) return out;
        for (JsonNode item : node) {
            if (!item.isObject()) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            item.fields().forEachRemaining(entry -> row.put(entry.getKey(),
                    entry.getValue().isValueNode() ? entry.getValue().asText() : entry.getValue()));
            out.add(row);
        }
        return out;
    }

    private ToolResult datasetList() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (var item : datasets.list(null, null, null)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", item.id());
            row.put("name", item.name());
            row.put("type", item.datasetType());
            row.put("rowCount", item.rowCount());
            row.put("columnCount", item.columnCount());
            items.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("datasets", items);
        return ToolResult.ok(write(result), 0);
    }

    /** 数据集字段定义 + 推荐角色/聚合 + 样例行。 */
    private ToolResult describeDataset(JsonNode args) {
        if (args == null || !args.has("datasetId")) return ToolResult.fail("缺少 datasetId 参数");
        long datasetId = args.get("datasetId").asLong();
        var detail = datasets.detail(datasetId);
        List<Map<String, Object>> columns = new ArrayList<>();
        for (var column : detail.columns()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", column.name());
            row.put("dataType", column.dataType());
            row.put("role", com.cdcplatform.service.bi.BiChartAdvisor.roleOf(column.dataType()));
            if (com.cdcplatform.service.bi.BiChartAdvisor.numeric(column.dataType())) {
                row.put("suggestedAgg", com.cdcplatform.service.bi.BiChartAdvisor.suggestedAgg(
                        column.name(), column.dataType()));
            }
            if (com.cdcplatform.service.bi.BiChartAdvisor.timeLike(column.dataType())) {
                row.put("timeLike", true);
            }
            columns.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("datasetId", datasetId);
        result.put("name", detail.dataset().name());
        result.put("type", detail.dataset().datasetType());
        result.put("rowCount", detail.dataset().rowCount());
        result.put("columns", columns);
        if (!detail.columns().isEmpty()) {
            try {
                Map<String, Object> config = Map.of(
                        "dimensions", List.of(Map.of("column", detail.columns().get(0).name())),
                        "metrics", List.of(), "limit", 3);
                var sample = dashboards.preview(datasetId, config, 0L, 3);
                result.put("sample", Map.of("columns", sample.columns(), "rows", sample.rows()));
            } catch (Exception ignored) { /* 取样失败不影响字段说明 */ }
        }
        return ToolResult.ok(write(result), 0);
    }

    /** 试算卡片配置，不落库。 */
    private ToolResult previewCard(JsonNode args) {
        if (args == null || !args.has("datasetId")) return ToolResult.fail("缺少 datasetId 参数");
        long datasetId = args.get("datasetId").asLong();
        @SuppressWarnings("unchecked")
        Map<String, Object> config = args.has("config") && args.get("config").isObject()
                ? json.convertValue(args.get("config"), Map.class) : Map.of();
        int limit = args.has("limit") ? Math.max(1, Math.min(50, args.get("limit").asInt())) : 10;
        try {
            var result = dashboards.preview(datasetId, config, 0L, limit);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("columns", result.columns());
            out.put("rows", result.rows());
            out.put("truncated", result.truncated());
            out.put("total", result.total());
            out.put("elapsedMs", result.elapsedMs());
            return ToolResult.ok(write(out), result.rows().size());
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return ToolResult.fail(message);
        }
    }

    /** 数据集展示列名，用于卡片字段校验。 */
    private Set<String> columnNames(long datasetId) {
        return datasets.detail(datasetId).columns().stream()
                .map(column -> column.name())
                .collect(java.util.stream.Collectors.toSet());
    }

    /** 生成"新增卡片"提案：校验 + 试算，不写库。 */
    private ToolResult proposeAddCard(JsonNode args, AgentContext ctx) {
        if (!ctx.canWriteDashboard()) {
            return ToolResult.fail("当前页面不能修改看板：需要在编辑器页并具有管理员权限");
        }
        if (args == null || !args.has("cards") || !args.get("cards").isArray()
                || args.get("cards").isEmpty()) {
            return ToolResult.fail("缺少 cards 参数");
        }
        if (args.get("cards").size() > 8) return ToolResult.fail("一次最多新增 8 张卡片");
        var detail = dashboards.draft(ctx.dashboardId());
        int baseVersion = detail.dashboard().version();
        List<BiCard> existing = new ArrayList<>(detail.cards());
        // 同一会话里已生成但未确认的提案也占着格子：预览必须给真实可用的坐标，
        // 否则用户会看到几份提案的卡片全叠在同一个位置。
        try {
            for (var pending : proposals.list(ctx.conversationId(), ctx.ownerId())) {
                if (!pending.pending() || !"DASHBOARD_ADD_CARD".equals(pending.kind())) continue;
                if (pending.targetId() == null || !pending.targetId().equals(ctx.dashboardId())) continue;
                JsonNode previewJson = json.readTree(
                        pending.previewJson() == null ? "{}" : pending.previewJson());
                for (JsonNode item : previewJson.path("cards")) {
                    JsonNode layout = item.path("layout");
                    existing.add(new BiCard(null, item.path("type").asText("bar"), "", null,
                            layout.path("x").asInt(0), layout.path("y").asInt(0),
                            layout.path("w").asInt(6), layout.path("h").asInt(8), Map.of()));
                }
            }
        } catch (Exception ignored) { /* 读不到历史提案不影响本次生成 */ }
        List<Map<String, Object>> payloadCards = new ArrayList<>();
        List<Map<String, Object>> previewCards = new ArrayList<>();
        for (JsonNode node : args.get("cards")) {
            String type = node.path("type").asText("bar").toLowerCase(java.util.Locale.ROOT);
            Long datasetId = node.hasNonNull("datasetId") ? node.get("datasetId").asLong() : null;
            if (datasetId == null) return ToolResult.fail("卡片缺少 datasetId");
            Set<String> columns;
            try {
                columns = columnNames(datasetId);
            } catch (Exception e) {
                return ToolResult.fail("数据集不存在：" + datasetId);
            }
            // 位置一律由系统排布：模型给的 layout 十有八九是同一个 {x:0,y:0}，照搬就会全叠在一起
            int[] rect = BiCardLayout.place(existing, type);
            @SuppressWarnings("unchecked")
            Map<String, Object> rawConfig = node.has("config") && node.get("config").isObject()
                    ? json.convertValue(node.get("config"), Map.class) : Map.of();
            Map<String, Object> config = BiCardRules.normalizeConfig(type, rawConfig);
            String title = node.path("title").asText("");
            BiCard biCard = new BiCard(null, type, title, datasetId, rect[0], rect[1], rect[2], rect[3], config);
            var errors = BiCardRules.validate(biCard, columns);
            if (!errors.isEmpty()) return ToolResult.fail(errors.get(0));
            Map<String, Object> sample;
            try {
                sample = previewSample(ctx.dashboardId(), biCard);
            } catch (Exception e) {
                return ToolResult.fail("试算失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
            }
            // 日期用等号是最常见的踩坑：模型想「只看今天」，结果整表只剩当天那几行
            if (isEmptyRows(sample) || (rowCount(sample) <= 1 && hasNarrowDateFilter(datasetId, config))) {
                return ToolResult.fail("卡片「" + (title.isBlank() ? type : title)
                        + "」试算只有 " + rowCount(sample) + " 行数据：日期不能用等号/小于号，"
                        + "那会把数据砍到只剩当天。请去掉卡片里的日期条件，改用看板筛选器"
                        + "（dashboardFilters，type=date，from/to 留空），让用户在页面顶部自己选范围。");
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("type", type);
            payload.put("title", title);
            payload.put("datasetId", datasetId);
            payload.put("config", config);
            payload.put("layout", Map.of("x", rect[0], "y", rect[1], "w", rect[2], "h", rect[3]));
            payloadCards.add(payload);

            Map<String, Object> preview = new LinkedHashMap<>(payload);
            preview.put("columns", sample.get("columns"));
            preview.put("rows", sample.get("rows"));
            previewCards.add(preview);

            existing.add(biCard); // 下一张卡片的追加位置据此计算
        }
        Map<String, Object> argsPayload = new LinkedHashMap<>();
        argsPayload.put("dashboardId", ctx.dashboardId());
        argsPayload.put("baseVersion", baseVersion);
        argsPayload.put("cards", payloadCards);
        Map<String, Object> previewPayload = new LinkedHashMap<>();
        previewPayload.put("dashboardId", ctx.dashboardId());
        previewPayload.put("dashboardTitle", detail.dashboard().name());
        previewPayload.put("cards", previewCards);
        List<Map<String, Object>> dashboardFilters = parseDashboardFilters(args.path("dashboardFilters"));
        if (!dashboardFilters.isEmpty()) {
            argsPayload.put("dashboardFilters", dashboardFilters);
            previewPayload.put("dashboardFilters", dashboardFilters);
        }
        AgentProposal proposal;
        try {
            proposal = proposals.create(ctx.assistantId(), ctx.conversationId(), ctx.ownerId(),
                    "propose_add_card", "DASHBOARD_ADD_CARD", "DASHBOARD", ctx.dashboardId(),
                    baseVersion, write(argsPayload), write(previewPayload), ctx.username());
        } catch (Exception e) {
            return ToolResult.fail("生成提案失败：" + e.getMessage());
        }
        String summary = "在看板「" + detail.dashboard().name() + "」新增 " + payloadCards.size() + " 张卡片";
        return proposalResult(proposal.id(), summary, ctx.dashboardId(), previewCards);
    }

    /** 生成"修改卡片"提案：config 整体替换，不写库。 */
    private ToolResult proposeUpdateCard(JsonNode args, AgentContext ctx) {
        if (!ctx.canWriteDashboard()) {
            return ToolResult.fail("当前页面不能修改看板：需要在编辑器页并具有管理员权限");
        }
        if (args == null || !args.has("cardId") || !args.has("card")) {
            return ToolResult.fail("缺少 cardId 或 card 参数");
        }
        long cardId = args.get("cardId").asLong();
        var detail = dashboards.draft(ctx.dashboardId());
        int baseVersion = detail.dashboard().version();
        BiCard original = detail.cards().stream()
                .filter(card -> card.id() != null && card.id() == cardId)
                .findFirst().orElse(null);
        if (original == null) return ToolResult.fail("卡片不存在：" + cardId);
        JsonNode node = args.get("card");
        String type = node.hasNonNull("type")
                ? node.path("type").asText(original.type()).toLowerCase(java.util.Locale.ROOT)
                : original.type();
        Long datasetId = node.hasNonNull("datasetId") ? node.get("datasetId").asLong() : original.datasetId();
        String title = node.hasNonNull("title") ? node.path("title").asText("") : original.title();
        @SuppressWarnings("unchecked")
        Map<String, Object> config = node.has("config") && node.get("config").isObject()
                ? json.convertValue(node.get("config"), Map.class) : original.config();
        Set<String> columns = datasetId == null ? null : columnNames(datasetId);
        BiCard card = new BiCard(cardId, type, title, datasetId,
                original.x(), original.y(), original.w(), original.h(), config);
        var errors = BiCardRules.validate(card, columns);
        if (!errors.isEmpty()) return ToolResult.fail(errors.get(0));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("title", title);
        payload.put("datasetId", datasetId);
        payload.put("config", config);
        Map<String, Object> argsPayload = new LinkedHashMap<>();
        argsPayload.put("dashboardId", ctx.dashboardId());
        argsPayload.put("baseVersion", baseVersion);
        argsPayload.put("cardId", cardId);
        argsPayload.put("card", payload);
        Map<String, Object> previewPayload = new LinkedHashMap<>();
        previewPayload.put("dashboardId", ctx.dashboardId());
        previewPayload.put("dashboardTitle", detail.dashboard().name());
        previewPayload.put("cardId", cardId);
        previewPayload.put("card", payload);
        AgentProposal proposal;
        try {
            proposal = proposals.create(ctx.assistantId(), ctx.conversationId(), ctx.ownerId(),
                    "propose_update_card", "DASHBOARD_UPDATE_CARD", "DASHBOARD", ctx.dashboardId(),
                    baseVersion, write(argsPayload), write(previewPayload), ctx.username());
        } catch (Exception e) {
            return ToolResult.fail("生成提案失败：" + e.getMessage());
        }
        String summary = "修改看板「" + detail.dashboard().name() + "」里的卡片「"
                + (title.isBlank() ? original.title() : title) + "」";
        return proposalResult(proposal.id(), summary, ctx.dashboardId(),
                List.of(previewPayload));
    }

    /** 生成"新建看板"提案：校验卡片并试算，不写库。 */
    private ToolResult proposeCreateDashboard(JsonNode args, AgentContext ctx) {
        if (!"ADMIN".equals(ctx.role())) return ToolResult.fail("需要管理员权限才能新建看板");
        String name = args == null ? "" : args.path("name").asText("");
        if (name.isBlank()) return ToolResult.fail("缺少看板名称 name");
        String description = args.path("description").asText("");
        Long folderId = args.hasNonNull("folderId") ? args.get("folderId").asLong() : null;
        List<Map<String, Object>> payloadCards = new ArrayList<>();
        List<Map<String, Object>> previewCards = new ArrayList<>();
        List<BiCard> temp = new ArrayList<>();
        JsonNode cardsNode = args.path("cards");
        if (cardsNode.isArray()) {
            if (cardsNode.size() > 8) return ToolResult.fail("一次最多 8 张卡片");
            for (JsonNode node : cardsNode) {
                String type = node.path("type").asText("bar").toLowerCase(java.util.Locale.ROOT);
                Long datasetId = node.hasNonNull("datasetId") ? node.get("datasetId").asLong() : null;
                if (datasetId == null) return ToolResult.fail("卡片缺少 datasetId");
                Set<String> columns;
                try {
                    columns = columnNames(datasetId);
                } catch (Exception e) {
                    return ToolResult.fail("数据集不存在：" + datasetId);
                }
                // 同样不采信模型的 layout，由系统按货架式排布
                int[] rect = BiCardLayout.place(temp, type);
                @SuppressWarnings("unchecked")
                Map<String, Object> rawConfig = node.has("config") && node.get("config").isObject()
                        ? json.convertValue(node.get("config"), Map.class) : Map.of();
                Map<String, Object> config = BiCardRules.normalizeConfig(type, rawConfig);
                String title = node.path("title").asText("");
                BiCard card = new BiCard(null, type, title, datasetId, rect[0], rect[1], rect[2], rect[3], config);
                var errors = BiCardRules.validate(card, columns);
                if (!errors.isEmpty()) return ToolResult.fail(errors.get(0));
                Map<String, Object> sample;
                try {
                    sample = previewSample(0L, card);
                } catch (Exception e) {
                    return ToolResult.fail("试算失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
                }
                if (isEmptyRows(sample) || (rowCount(sample) <= 1 && hasNarrowDateFilter(datasetId, config))) {
                    return ToolResult.fail("卡片「" + (title.isBlank() ? type : title)
                            + "」试算只有 " + rowCount(sample) + " 行数据：日期不能用等号/小于号，"
                            + "那会把数据砍到只剩当天。请去掉卡片里的日期条件，改用看板筛选器"
                            + "（dashboardFilters，type=date，from/to 留空）。");
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("type", type);
                payload.put("title", title);
                payload.put("datasetId", datasetId);
                payload.put("config", config);
                payload.put("layout", Map.of("x", rect[0], "y", rect[1], "w", rect[2], "h", rect[3]));
                payloadCards.add(payload);
                Map<String, Object> preview = new LinkedHashMap<>(payload);
                preview.put("columns", sample.get("columns"));
                preview.put("rows", sample.get("rows"));
                previewCards.add(preview);
                temp.add(card);
            }
        }
        Map<String, Object> argsPayload = new LinkedHashMap<>();
        argsPayload.put("name", name);
        argsPayload.put("description", description);
        if (folderId != null) argsPayload.put("folderId", folderId);
        argsPayload.put("cards", payloadCards);
        Map<String, Object> previewPayload = new LinkedHashMap<>();
        previewPayload.put("dashboardTitle", name);
        previewPayload.put("cards", previewCards);
        List<Map<String, Object>> dashboardFilters = parseDashboardFilters(
                args == null ? null : args.path("dashboardFilters"));
        if (!dashboardFilters.isEmpty()) {
            argsPayload.put("dashboardFilters", dashboardFilters);
            previewPayload.put("dashboardFilters", dashboardFilters);
        }
        AgentProposal proposal;
        try {
            proposal = proposals.create(ctx.assistantId(), ctx.conversationId(), ctx.ownerId(),
                    "propose_create_dashboard", "DASHBOARD_CREATE", "DASHBOARD", null,
                    null, write(argsPayload), write(previewPayload), ctx.username());
        } catch (Exception e) {
            return ToolResult.fail("生成提案失败：" + e.getMessage());
        }
        String summary = "新建看板「" + name + "」，包含 " + payloadCards.size() + " 张卡片";
        if (ctx.hasDashboard()) {
            // 已经在某个看板里却要新建，是用户最容易误确认的一步，摘要里点明
            summary += "（新建的是独立看板，不会加到当前看板）";
        }
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("proposalId", proposal.id());
        content.put("status", "PENDING");
        content.put("needsConfirm", true);
        content.put("summary", summary);
        content.put("hint", "提案尚未执行，请提示用户点击「确认执行」，不要声称已创建。");
        Map<String, Object> uiPreview = new LinkedHashMap<>();
        uiPreview.put("summary", summary);
        uiPreview.put("dashboardTitle", name);
        uiPreview.put("cards", previewCards);
        return ToolResult.proposal(write(content), proposal.id(), uiPreview);
    }

    private static int rowCount(Map<String, Object> sample) {
        return sample != null && sample.get("rows") instanceof List<?> rows ? rows.size() : 0;
    }

    /**
     * 解析模型给的看板筛选器，转成前端筛选器条认识的结构。
     *
     * <p>值一律留空：筛选器默认不过滤，数据保持全量，用户在页面顶部选值后才生效。
     * 这比把日期写死在卡片里安全得多——写死会把整表筛成当天那几行。
     */
    private List<Map<String, Object>> parseDashboardFilters(JsonNode node) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (node == null || !node.isArray()) return out;
        int seq = 0;
        for (JsonNode item : node) {
            if (!item.isObject()) continue;
            Long datasetId = item.hasNonNull("datasetId") ? item.get("datasetId").asLong() : null;
            String column = item.path("column").asText("").trim();
            if (datasetId == null || column.isBlank()) continue;
            String type = item.path("type").asText("select").trim().toLowerCase(java.util.Locale.ROOT);
            if (!List.of("select", "date", "quick", "range", "condition").contains(type)) type = "select";
            String name = item.path("name").asText("");
            seq += 1;
            Map<String, Object> filter = new LinkedHashMap<>();
            filter.put("id", "ai" + seq);
            filter.put("type", type);
            filter.put("name", name.isBlank() ? column : name);
            filter.put("datasetId", datasetId);
            filter.put("column", column);
            filter.put("clearable", true);
            if ("select".equals(type)) {
                filter.put("multiple", true);
                filter.put("values", List.of());
                filter.put("exclude", false);
            } else if ("condition".equals(type)) {
                filter.put("op", "CONTAINS");
                filter.put("keyword", "");
            } else {
                filter.put("valueOp", "BETWEEN");
                filter.put("from", "");
                filter.put("to", "");
                filter.put("quick", "");
                if ("quick".equals(type)) {
                    // 快捷日期区间：不给可选项就是全部可选，查询时按 from/to 走
                    filter.put("options", List.of());
                }
            }
            out.add(filter);
        }
        return out;
    }

    /**
     * 卡片里是否有"把日期卡死在某一天"的条件。
     *
     * <p>模型经常写 {@code ZRQ = 今天}，本意是"看最新库存"，实际会把整表筛成当天那几行，
     * 图表就只剩一根柱子、合计也全错。这种条件要引导它改用看板筛选器。
     */
    private boolean hasNarrowDateFilter(long datasetId, Map<String, Object> config) {
        String dateColumn = firstDateColumn(datasetId);
        if (dateColumn == null) return false;
        Object filters = config.get("filters");
        if (!(filters instanceof List<?> list)) return false;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) continue;
            if (!dateColumn.equals(String.valueOf(map.get("column")))) continue;
            String op = String.valueOf(map.get("op")).trim().toUpperCase(java.util.Locale.ROOT);
            if ("=".equals(op) || "<=".equals(op) || "<".equals(op)) return true;
        }
        return false;
    }

    private static boolean isEmptyRows(Map<String, Object> sample) {
        return sample == null || (sample.get("rows") instanceof List<?> rows && rows.isEmpty());
    }

    private String firstDateColumn(long datasetId) {
        try {
            for (var column : datasets.detail(datasetId).columns()) {
                if (com.cdcplatform.service.bi.BiChartAdvisor.timeLike(column.dataType())) {
                    return column.name();
                }
            }
        } catch (Exception ignored) { /* 取不到列信息就不补 */ }
        return null;
    }

    /**
     * 试算只取前几行给用户看，必须临时压一个小 limit。
     *
     * <p>卡片本身不再设 limit（避免截断分组数据），若直接拿它去试算，
     * 一次会取到服务端上限那么多行，生成 8 张卡时会把整轮对话拖到超时。
     */
    private Map<String, Object> previewSample(long dashboardId, BiCard card) {
        Map<String, Object> probe = new LinkedHashMap<>(card.config());
        probe.put("limit", 20);
        BiCard temp = new BiCard(null, card.type(), card.title(), card.datasetId(),
                card.x(), card.y(), card.w(), card.h(), probe);
        var result = dashboards.previewCard(dashboardId, temp);
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("columns", result.columns());
        sample.put("rows", result.rows().size() > 8 ? result.rows().subList(0, 8) : result.rows());
        return sample;
    }

    private ToolResult proposalResult(long proposalId, String summary, long dashboardId,
                                      List<Map<String, Object>> cards) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("proposalId", proposalId);
        content.put("status", "PENDING");
        content.put("needsConfirm", true);
        content.put("summary", summary);
        content.put("hint", "提案尚未执行，请提示用户点击「确认执行」，不要声称已保存。");
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("summary", summary);
        preview.put("dashboardId", dashboardId);
        preview.put("cards", cards);
        return ToolResult.proposal(write(content), proposalId, preview);
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception e) { return "{\"error\":\"结果序列化失败\"}"; }
    }
}
