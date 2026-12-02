package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentProposal;
import com.cdcplatform.model.dev.DevFlow;
import com.cdcplatform.model.dev.DevGraph;
import com.cdcplatform.repository.ConfigRepository;
import com.cdcplatform.repository.DevFlowRepository;
import com.cdcplatform.service.dev.DevFlowChainGuard;
import com.cdcplatform.service.dev.DevGraphValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 数据开发（ETL）工具：查连接/数据流、校验图、生成建流/改流提案。
 *
 * <p>与看板一样，写操作只产出提案，不直接落库。
 */
@Component
public class AgentDevTools {
    private static final Set<String> NAMES = Set.of(
            "list_connections", "list_flows", "get_flow", "validate_flow_graph",
            "propose_create_flow", "propose_update_flow");

    private final DevFlowRepository flows;
    private final ConfigRepository configs;
    private final DevGraphValidator validator;
    private final DevFlowChainGuard chains;
    private final AgentProposalService proposals;
    private final ObjectMapper json;

    public AgentDevTools(DevFlowRepository flows, ConfigRepository configs,
                         DevGraphValidator validator, DevFlowChainGuard chains,
                         AgentProposalService proposals, ObjectMapper json) {
        this.flows = flows;
        this.configs = configs;
        this.validator = validator;
        this.chains = chains;
        this.proposals = proposals;
        this.json = json;
    }

    public static boolean handles(String name) {
        return name != null && NAMES.contains(name);
    }

    public List<Map<String, Object>> specs(boolean canWrite) {
        List<Map<String, Object>> tools = new ArrayList<>();
        tools.add(tool("list_connections",
                "列出可用的源连接与目标连接（id、名称、类型）。生成数据流前先调这个拿 sourceId / targetId。",
                Map.of("type", "object", "properties", Map.of(), "required", List.of())));
        tools.add(tool("list_flows", "列出数据流（id、名称、状态、版本）。修改现有数据流前先调这个找 flowId。",
                Map.of("type", "object", "properties", Map.of(
                        "q", Map.of("type", "string", "description", "按名称搜索，可留空")),
                        "required", List.of())));
        tools.add(tool("get_flow", "读取一条数据流的完整图定义（节点与边）与版本，用于修改。",
                Map.of("type", "object", "properties", Map.of(
                        "flowId", Map.of("type", "integer", "description", "数据流 ID")),
                        "required", List.of("flowId"))));
        tools.add(tool("validate_flow_graph",
                "校验数据流图：节点类型、入度、无环、必须有输出节点、算子必填项。生成提案前必须调这个，valid=true 才继续。",
                Map.of("type", "object", "properties", Map.of(
                        "graph", Map.of("type", "object", "description", "图定义 {nodes:[],edges:[]}"),
                        "flowId", Map.of("type", "integer", "description", "修改现有流时传入，用于子任务成环检查")),
                        "required", List.of("graph"))));
        if (canWrite) {
            tools.add(tool("propose_create_flow", "新建数据流。只生成待确认方案，不会立即创建。",
                    Map.of("type", "object", "properties", Map.of(
                            "name", Map.of("type", "string", "description", "数据流名称"),
                            "description", Map.of("type", "string", "description", "说明"),
                            "folderId", Map.of("type", "integer", "description", "所属文件夹 ID，可留空"),
                            "graph", Map.of("type", "object", "description", "图定义 {nodes:[],edges:[]}")),
                            "required", List.of("name", "graph"))));
            tools.add(tool("propose_update_flow", "修改现有数据流的图。只生成待确认方案。",
                    Map.of("type", "object", "properties", Map.of(
                            "flowId", Map.of("type", "integer", "description", "数据流 ID"),
                            "name", Map.of("type", "string", "description", "新名称，可留空保持不变"),
                            "description", Map.of("type", "string", "description", "新说明，可留空"),
                            "graph", Map.of("type", "object", "description", "完整图定义")),
                            "required", List.of("flowId", "graph"))));
        }
        return tools;
    }

    public AgentToolRegistry.ToolResult execute(String name, JsonNode args,
                                                AgentToolRegistry.AgentContext ctx) {
        return switch (name == null ? "" : name) {
            case "list_connections" -> listConnections();
            case "list_flows" -> listFlows(args);
            case "get_flow" -> getFlow(args);
            case "validate_flow_graph" -> validateGraph(args);
            case "propose_create_flow" -> proposeCreate(args, ctx);
            case "propose_update_flow" -> proposeUpdate(args, ctx);
            default -> AgentToolRegistry.ToolResult.fail("未知工具：" + name);
        };
    }

    private AgentToolRegistry.ToolResult listConnections() {
        List<Map<String, Object>> sources = new ArrayList<>();
        for (var source : configs.sources()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", source.id());
            row.put("name", source.name());
            row.put("dbType", String.valueOf(source.dbType()));
            sources.add(row);
        }
        List<Map<String, Object>> targets = new ArrayList<>();
        for (var target : configs.targets()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", target.id());
            row.put("name", target.name());
            row.put("targetType", String.valueOf(target.targetType()));
            targets.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sources", sources);
        out.put("targets", targets);
        return AgentToolRegistry.ToolResult.ok(write(out), 0);
    }

    private AgentToolRegistry.ToolResult listFlows(JsonNode args) {
        String q = args == null ? null : args.path("q").asText(null);
        List<Map<String, Object>> items = new ArrayList<>();
        for (DevFlow flow : flows.flows(q, null, null)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", flow.id());
            row.put("name", flow.name());
            row.put("status", flow.status());
            row.put("version", flow.version());
            items.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("flows", items);
        return AgentToolRegistry.ToolResult.ok(write(out), 0);
    }

    private AgentToolRegistry.ToolResult getFlow(JsonNode args) {
        if (args == null || !args.has("flowId")) return AgentToolRegistry.ToolResult.fail("缺少 flowId 参数");
        long flowId = args.get("flowId").asLong();
        DevFlow flow;
        try {
            flow = flows.flow(flowId);
        } catch (Exception e) {
            return AgentToolRegistry.ToolResult.fail("数据流不存在：" + flowId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("flowId", flowId);
        out.put("name", flow.name());
        out.put("version", flow.version());
        out.put("graph", json.convertValue(flows.parseGraph(flow.graphJson()), Map.class));
        return AgentToolRegistry.ToolResult.ok(write(out), 0);
    }

    private AgentToolRegistry.ToolResult validateGraph(JsonNode args) {
        if (args == null || !args.has("graph")) return AgentToolRegistry.ToolResult.fail("缺少 graph 参数");
        DevGraph graph;
        try {
            graph = json.convertValue(args.get("graph"), DevGraph.class);
        } catch (Exception e) {
            return AgentToolRegistry.ToolResult.fail("图结构无法解析：" + e.getMessage());
        }
        Long flowId = args.hasNonNull("flowId") ? args.get("flowId").asLong() : null;
        DevGraphValidator.Report report = validator.validate(graph, true);
        List<String> chainProblems = chains.problems(flowId, graph);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("valid", report.valid() && chainProblems.isEmpty());
        out.put("errors", report.errors().stream()
                .map(issue -> (issue.nodeKey() == null ? "" : issue.nodeKey() + " ")
                        + issue.field() + ": " + issue.message())
                .toList());
        out.put("order", report.order());
        out.put("chainProblems", chainProblems);
        return AgentToolRegistry.ToolResult.ok(write(out), 0);
    }

    private AgentToolRegistry.ToolResult proposeCreate(JsonNode args, AgentToolRegistry.AgentContext ctx) {
        if (!ctx.canWriteDev()) return AgentToolRegistry.ToolResult.fail("需要管理员权限才能创建数据流");
        String name = args == null ? "" : args.path("name").asText("");
        if (name.isBlank()) return AgentToolRegistry.ToolResult.fail("缺少 name 参数");
        DevGraph graph;
        try {
            graph = json.convertValue(args.get("graph"), DevGraph.class);
        } catch (Exception e) {
            return AgentToolRegistry.ToolResult.fail("图结构无法解析：" + e.getMessage());
        }
        DevGraphValidator.Report report = validator.validate(graph, true);
        List<String> chainProblems = chains.problems(null, graph);
        if (!report.valid() || !chainProblems.isEmpty()) {
            return AgentToolRegistry.ToolResult.fail(validationMessage(report, chainProblems));
        }
        String description = args.path("description").asText("");
        Long folderId = args.hasNonNull("folderId") ? args.get("folderId").asLong() : null;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("description", description);
        if (folderId != null) payload.put("folderId", folderId);
        payload.put("graph", json.convertValue(graph, Map.class));
        Map<String, Object> preview = flowPreview(name, graph);
        AgentProposal proposal;
        try {
            proposal = proposals.create(ctx.assistantId(), ctx.conversationId(), ctx.ownerId(),
                    "propose_create_flow", "FLOW_CREATE", "FLOW", null, null,
                    write(payload), write(preview), ctx.username());
        } catch (Exception e) {
            return AgentToolRegistry.ToolResult.fail("生成提案失败：" + e.getMessage());
        }
        return proposalResult(proposal.id(), "新建数据流「" + name + "」", preview);
    }

    private AgentToolRegistry.ToolResult proposeUpdate(JsonNode args, AgentToolRegistry.AgentContext ctx) {
        if (!ctx.canWriteDev()) return AgentToolRegistry.ToolResult.fail("需要管理员权限才能修改数据流");
        if (args == null || !args.has("flowId") || !args.has("graph")) {
            return AgentToolRegistry.ToolResult.fail("缺少 flowId 或 graph 参数");
        }
        long flowId = args.get("flowId").asLong();
        DevFlow flow;
        try {
            flow = flows.flow(flowId);
        } catch (Exception e) {
            return AgentToolRegistry.ToolResult.fail("数据流不存在：" + flowId);
        }
        DevGraph graph;
        try {
            graph = json.convertValue(args.get("graph"), DevGraph.class);
        } catch (Exception e) {
            return AgentToolRegistry.ToolResult.fail("图结构无法解析：" + e.getMessage());
        }
        DevGraphValidator.Report report = validator.validate(graph, true);
        List<String> chainProblems = chains.problems(flowId, graph);
        if (!report.valid() || !chainProblems.isEmpty()) {
            return AgentToolRegistry.ToolResult.fail(validationMessage(report, chainProblems));
        }
        String name = args.hasNonNull("name") ? args.path("name").asText("") : flow.name();
        String description = args.hasNonNull("description")
                ? args.path("description").asText("") : flow.description();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("flowId", flowId);
        payload.put("baseVersion", flow.version());
        payload.put("name", name);
        payload.put("description", description);
        payload.put("graph", json.convertValue(graph, Map.class));
        Map<String, Object> preview = flowPreview(name, graph);
        preview.put("flowId", flowId);
        AgentProposal proposal;
        try {
            proposal = proposals.create(ctx.assistantId(), ctx.conversationId(), ctx.ownerId(),
                    "propose_update_flow", "FLOW_UPDATE", "FLOW", flowId, flow.version(),
                    write(payload), write(preview), ctx.username());
        } catch (Exception e) {
            return AgentToolRegistry.ToolResult.fail("生成提案失败：" + e.getMessage());
        }
        return proposalResult(proposal.id(), "修改数据流「" + name + "」", preview);
    }

    private Map<String, Object> flowPreview(String name, DevGraph graph) {
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("summary", "数据流「" + name + "」");
        preview.put("nodeCount", graph.nodes() == null ? 0 : graph.nodes().size());
        preview.put("edgeCount", graph.edges() == null ? 0 : graph.edges().size());
        preview.put("nodes", graph.nodes() == null ? List.of() : graph.nodes().stream()
                .map(node -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", node.id());
                    row.put("type", node.type());
                    row.put("name", node.name());
                    return row;
                }).toList());
        preview.put("edges", graph.edges() == null ? List.of() : graph.edges().stream()
                .map(edge -> Map.of("from", edge.from(), "to", edge.to())).toList());
        return preview;
    }

    private static String validationMessage(DevGraphValidator.Report report, List<String> chainProblems) {
        List<String> problems = new ArrayList<>();
        report.errors().stream().limit(3).forEach(issue ->
                problems.add((issue.nodeKey() == null ? "" : issue.nodeKey() + " ")
                        + issue.field() + ": " + issue.message()));
        problems.addAll(chainProblems);
        return "图校验未通过：" + String.join("；", problems);
    }

    private AgentToolRegistry.ToolResult proposalResult(long proposalId, String summary,
                                                        Map<String, Object> preview) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("proposalId", proposalId);
        content.put("status", "PENDING");
        content.put("needsConfirm", true);
        content.put("summary", summary);
        content.put("hint", "提案尚未执行，请提示用户点击「确认执行」，不要声称已保存或已运行。");
        Map<String, Object> uiPreview = new LinkedHashMap<>(preview);
        uiPreview.put("summary", summary);
        return AgentToolRegistry.ToolResult.proposal(write(content), proposalId, uiPreview);
    }

    private static Map<String, Object> tool(String name, String description,
                                            Map<String, Object> parameters) {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", name);
        function.put("description", description);
        function.put("parameters", parameters);
        return Map.of("type", "function", "function", function);
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception e) { return "{\"error\":\"结果序列化失败\"}"; }
    }
}
