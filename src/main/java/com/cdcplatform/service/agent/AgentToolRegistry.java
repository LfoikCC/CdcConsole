package com.cdcplatform.service.agent;

import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.service.bi.BiDashboardService;
import com.cdcplatform.service.bi.BiQueryService;
import com.cdcplatform.service.bi.BiQueryBuilder;
import com.cdcplatform.service.dataset.DatasetService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
    private final ObjectMapper json;

    public AgentToolRegistry(BiDashboardService dashboards, BiQueryService queries,
                             DatasetService datasets, ObjectMapper json) {
        this.dashboards = dashboards;
        this.queries = queries;
        this.datasets = datasets;
        this.json = json;
    }

    public record AgentContext(long ownerId, Long dashboardId, String mode) {
        public boolean hasDashboard() { return dashboardId != null && dashboardId > 0; }
        public boolean editing() { return "edit".equals(mode); }
    }

    public record ToolResult(String content, int rowCount, String error) {
        static ToolResult ok(String content, int rows) { return new ToolResult(content, rows, null); }
        static ToolResult fail(String message) { return new ToolResult("{\"error\":" + quote(message) + "}", 0, message); }
        private static String quote(String text) {
            if (text == null) return "\"\"";
            return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\"";
        }
    }

    /** OpenAI tools 数组：schema 用 Map 手写，避免额外依赖。 */
    public List<Map<String, Object>> specs() {
        List<Map<String, Object>> tools = new ArrayList<>();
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
            return switch (name == null ? "" : name) {
                case "get_dashboard_context" -> dashboardContext(ctx);
                case "query_card_data" -> cardData(args, ctx);
                case "aggregate_card_data" -> aggregateData(args, ctx);
                default -> ToolResult.fail("未知工具：" + name);
            };
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("agent tool failed owner={} tool={}: {}", ctx.ownerId(), name, message);
            return ToolResult.fail(message.length() > 300 ? message.substring(0, 300) : message);
        }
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
            items.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("datasets", items);
        return ToolResult.ok(write(result), 0);
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception e) { return "{\"error\":\"结果序列化失败\"}"; }
    }
}
