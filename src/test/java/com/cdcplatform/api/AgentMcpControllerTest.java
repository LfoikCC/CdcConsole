package com.cdcplatform.api;

import com.cdcplatform.service.agent.AgentMcpContextStore;
import com.cdcplatform.service.agent.AgentToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** MCP 端点：协议握手、工具清单、token 校验与工具执行。 */
class AgentMcpControllerTest {

    private final ObjectMapper json = new ObjectMapper();
    private final AgentMcpContextStore store = new AgentMcpContextStore();

    private AgentToolRegistry mockTools() {
        AgentToolRegistry registry = Mockito.mock(AgentToolRegistry.class);
        var specs = List.of(Map.of("type", "function", "function", Map.of(
                "name", "get_dashboard_context",
                "description", "看板结构",
                "parameters", Map.of("type", "object", "properties", Map.of()))));
        Mockito.when(registry.specs()).thenReturn(specs);
        Mockito.when(registry.specs(Mockito.anyBoolean())).thenReturn(specs);
        Mockito.when(registry.specs(Mockito.nullable(AgentToolRegistry.AgentContext.class)))
                .thenReturn(specs);
        return registry;
    }

    private JsonNode call(AgentMcpController controller, String token, String body) {
        ResponseEntity<String> response = controller.handle(token, body);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        try { return json.readTree(response.getBody()); }
        catch (Exception e) { throw new AssertionError(e); }
    }

    @Test
    void initializeReturnsProtocolAndCapabilities() {
        var controller = new AgentMcpController(store, mockTools(), json);
        JsonNode out = call(controller, null,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");

        assertThat(out.path("result").path("protocolVersion").asText()).isEqualTo("2025-03-26");
        assertThat(out.path("result").path("capabilities").has("tools")).isTrue();
        assertThat(out.path("result").path("serverInfo").path("name").asText()).isNotEmpty();
    }

    @Test
    void initializeEchoesClientProtocolVersion() {
        var controller = new AgentMcpController(store, mockTools(), json);
        JsonNode out = call(controller, null,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2025-11-25\"}}");
        assertThat(out.path("result").path("protocolVersion").asText()).isEqualTo("2025-11-25");
    }

    @Test
    void toolsListConvertsOpenAiSpecToMcpFormat() {
        var controller = new AgentMcpController(store, mockTools(), json);
        JsonNode out = call(controller, null,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");

        JsonNode tool = out.path("result").path("tools").get(0);
        assertThat(tool.path("name").asText()).isEqualTo("get_dashboard_context");
        assertThat(tool.path("description").asText()).isEqualTo("看板结构");
        assertThat(tool.path("inputSchema").path("type").asText()).isEqualTo("object");
        assertThat(tool.path("annotations").path("readOnlyHint").asBoolean()).isTrue();
        assertThat(tool.has("function")).isFalse();
    }

    @Test
    void toolCallWithValidTokenExecutesTool() {
        AgentToolRegistry registry = mockTools();
        Mockito.when(registry.execute(Mockito.eq("get_dashboard_context"), Mockito.any(), Mockito.any()))
                .thenReturn(new AgentToolRegistry.ToolResult("{\"ok\":true}", 0, null));
        var controller = new AgentMcpController(store, registry, json);
        var ctx = new AgentToolRegistry.AgentContext(7L, 42L, "view");
        String token = store.register(ctx);

        JsonNode out = call(controller, token,
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"get_dashboard_context\",\"arguments\":{}}}");

        assertThat(out.path("result").path("content").get(0).path("text").asText()).contains("ok");
        assertThat(out.path("result").has("isError")).isFalse();
    }

    @Test
    void toolCallWithoutTokenIsRejected() {
        var controller = new AgentMcpController(store, mockTools(), json);
        JsonNode out = call(controller, null,
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"get_dashboard_context\",\"arguments\":{}}}");

        assertThat(out.path("result").path("isError").asBoolean()).isTrue();
        assertThat(out.path("result").path("content").get(0).path("text").asText()).contains("失效");
    }

    @Test
    void notificationNeedsNoResponseBody() {
        var controller = new AgentMcpController(store, mockTools(), json);
        ResponseEntity<String> response = controller.handle(null,
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody()).isNull();
    }

    @Test
    void unknownMethodReturnsJsonRpcError() {
        var controller = new AgentMcpController(store, mockTools(), json);
        JsonNode out = call(controller, null,
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"no_such_method\"}");
        assertThat(out.path("error").path("code").asInt()).isEqualTo(-32601);
    }
}
