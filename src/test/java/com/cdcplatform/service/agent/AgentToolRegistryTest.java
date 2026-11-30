package com.cdcplatform.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgentToolRegistryTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void specsDescribeThreeReadableTools() {
        AgentToolRegistry registry = new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class), json);
        List<Map<String, Object>> specs = registry.specs();
        assertEquals(3, specs.size());
        List<String> names = specs.stream()
                .map(item -> (String) ((Map<?, ?>) item.get("function")).get("name"))
                .toList();
        assertEquals(List.of("get_dashboard_context", "query_card_data", "aggregate_card_data"), names);
        Map<?, ?> query = (Map<?, ?>) ((Map<?, ?>) specs.get(1).get("function")).get("parameters");
        assertTrue(query.containsKey("cardId") || ((Map<?, ?>) query.get("properties")).containsKey("cardId"));
    }

    @Test
    void unknownToolReturnsErrorInsteadOfThrowing() {
        AgentToolRegistry registry = new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class), json);
        var result = registry.execute("no_such_tool", json.createObjectNode(),
                new AgentToolRegistry.AgentContext(1L, 7L, "view"));
        assertNotNull(result.error());
        assertTrue(result.content().contains("未知工具"));
    }

    @Test
    void contextWithoutDashboardIsRejected() {
        AgentToolRegistry registry = new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class), json);
        var result = registry.execute("query_card_data", json.createObjectNode().put("cardId", 3),
                new AgentToolRegistry.AgentContext(1L, null, null));
        assertEquals(0, result.rowCount());
        assertNotNull(result.error());
    }

    @Test
    void cardIdArgumentIsReadFromJson() throws Exception {
        JsonNode args = json.readTree("{\"cardId\":12,\"limit\":5}");
        assertEquals(12L, args.get("cardId").asLong());
        assertEquals(5, args.get("limit").asInt());
    }
}
