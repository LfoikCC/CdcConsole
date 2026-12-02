package com.cdcplatform.api;

import com.cdcplatform.service.agent.AgentMcpContextStore;
import com.cdcplatform.service.agent.AgentToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 给 CodeBuddy CLI 通道用的 MCP（Streamable HTTP）端点。
 *
 * <p>CLI 子进程没有登录态，因此不能放在 /api/ 下走会话鉴权；这里用一个短时效、
 * 一次性 token 保护：token 由 CLI 通道在启动时注册进 {@link AgentMcpContextStore}，
 * 通过 mcp.json 的 X-CDC-MCP-Token header 传入，本端点凭它拿到看板上下文。
 *
 * <p>只暴露 agent 已有的三个取数工具，不新增任何对外的写能力。
 */
@RestController
@RequestMapping("/mcp/agent")
public class AgentMcpController {
    private static final Logger log = LoggerFactory.getLogger(AgentMcpController.class);
    /** 客户端没带版本时的兜底；正常情况回显客户端请求的版本。 */
    private static final String FALLBACK_PROTOCOL_VERSION = "2025-03-26";
    private static final String TOKEN_HEADER = "X-CDC-MCP-Token";

    private final AgentMcpContextStore store;
    private final AgentToolRegistry tools;
    private final ObjectMapper json;

    public AgentMcpController(AgentMcpContextStore store, AgentToolRegistry tools, ObjectMapper json) {
        this.store = store;
        this.tools = tools;
        this.json = json;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> handle(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                         @RequestBody String body) {
        JsonNode request;
        try {
            request = json.readTree(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(rpc(null, error(null, -32700, "解析请求失败")));
        }
        String method = request.path("method").asText("");
        JsonNode id = request.get("id");
        // 通知类消息（无 id）不需要回包，202 即可，避免 SDK 等待一个不存在的响应
        if (id == null || id.isNull()) {
            return ResponseEntity.accepted().build();
        }

        Object result = switch (method) {
            case "initialize" -> initialize(request.path("params").path("protocolVersion").asText(""));
            case "ping" -> Map.of();
            case "tools/list" -> toolsList(token);
            case "tools/call" -> toolsCall(token, request.path("params"));
            default -> error(id, -32601, "未知方法：" + method);
        };
        // 业务错误已经在 result 里包成 error 对象，正常返回 200
        return ResponseEntity.ok()
                .header("Mcp-Session-Id", token == null ? "cdc-agent" : token)
                .body(rpc(id, result));
    }

    @DeleteMapping
    public ResponseEntity<Void> close() {
        return ResponseEntity.ok().build();
    }

    private Object initialize(String clientVersion) {
        ObjectNode root = json.createObjectNode();
        root.put("protocolVersion", clientVersion.isBlank() ? FALLBACK_PROTOCOL_VERSION : clientVersion);
        ObjectNode capabilities = root.putObject("capabilities");
        capabilities.set("tools", json.createObjectNode());
        ObjectNode serverInfo = root.putObject("serverInfo");
        serverInfo.put("name", "cdc-agent-tools");
        serverInfo.put("version", "1.0.0");
        return root;
    }

    private Object toolsList(String token) {
        // 工具清单由上下文决定：搜索开关、看板写权限
        AgentToolRegistry.AgentContext ctx = store.get(token);
        ObjectNode root = json.createObjectNode();
        ArrayNode array = root.putArray("tools");
        for (Map<String, Object> spec : tools.specs(ctx)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> fn = (Map<String, Object>) spec.get("function");
            ObjectNode item = array.addObject();
            item.put("name", String.valueOf(fn.get("name")));
            item.put("description", String.valueOf(fn.get("description")));
            item.set("inputSchema", json.valueToTree(fn.get("parameters")));
            // 只读工具声明后可并发；写工具（提案）必须标明非只读，避免 MCP 客户端误判
            ObjectNode annotations = item.putObject("annotations");
            boolean readOnly = AgentToolRegistry.kindOf(String.valueOf(fn.get("name")))
                    == AgentToolRegistry.ToolKind.READ;
            annotations.put("readOnlyHint", readOnly);
            annotations.put("destructiveHint", false);
            if (!readOnly) annotations.put("idempotentHint", false);
        }
        return root;
    }

    private Object toolsCall(String token, JsonNode params) {
        AgentToolRegistry.AgentContext ctx = store.get(token);
        if (ctx == null) {
            log.warn("MCP tool call with invalid/expired token");
            return callError("工具会话已失效，请重新发起提问");
        }
        String name = params.path("name").asText("");
        JsonNode args = params.get("arguments");
        AgentToolRegistry.ToolResult outcome = tools.execute(name, args, ctx);
        // 搜索结果收集到本次请求，CLI stream 结束后由客户端取回落库 + 展示来源 chip
        if ("web_search".equals(name) && outcome.error() == null) {
            try {
                JsonNode parsed = json.readTree(outcome.content());
                List<com.cdcplatform.model.agent.AgentModels.SearchResult> collected = new ArrayList<>();
                for (JsonNode item : parsed.path("results")) {
                    collected.add(new com.cdcplatform.model.agent.AgentModels.SearchResult(
                            item.path("title").asText(""), item.path("url").asText(""),
                            item.path("snippet").asText(""), null, null, null));
                }
                store.collectSearch(ctx.assistantId(),
                        parsed.path("query").asText(""), collected);
            } catch (Exception ignored) { /* 收集失败不影响回答本身 */ }
        }
        if (outcome.error() != null) {
            // 工具本身的执行错误回给模型，让它自行降级，而不是中断整轮对话
            return callResult(outcome.content(), true);
        }
        return callResult(outcome.content(), false);
    }

    private ObjectNode callResult(String text, boolean isError) {
        ObjectNode root = json.createObjectNode();
        ArrayNode content = root.putArray("content");
        ObjectNode block = content.addObject();
        block.put("type", "text");
        block.put("text", text);
        if (isError) root.put("isError", true);
        return root;
    }

    private ObjectNode callError(String message) {
        return callResult("{\"error\":\"" + message.replace("\"", "\\\"") + "\"}", true);
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode root = json.createObjectNode();
        if (id != null) root.set("id", id);
        ObjectNode err = root.putObject("error");
        err.put("code", code);
        err.put("message", message);
        return root;
    }

    private String rpc(JsonNode id, Object result) {
        ObjectNode root = json.createObjectNode();
        root.put("jsonrpc", "2.0");
        if (id != null) root.set("id", id);
        // result 里装 error 对象的场景（未知方法/解析失败）要用 error 字段
        if (result instanceof ObjectNode node && node.has("error") && node.path("error").has("code")) {
            root.set("error", node.get("error"));
        } else {
            root.set("result", json.valueToTree(result));
        }
        return root.toString();
    }
}
