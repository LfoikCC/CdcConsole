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
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class),
                Mockito.mock(AgentSearchService.class),
                Mockito.mock(AgentProposalService.class),
                Mockito.mock(AgentDevTools.class), json);
        List<Map<String, Object>> specs = registry.specs();
        assertEquals(6, specs.size());
        List<String> names = specs.stream()
                .map(item -> (String) ((Map<?, ?>) item.get("function")).get("name"))
                .toList();
        assertEquals(List.of("get_dashboard_context", "query_card_data", "aggregate_card_data",
                "list_datasets", "describe_dataset", "preview_dashboard_card"), names);
        Map<?, ?> query = (Map<?, ?>) ((Map<?, ?>) specs.get(1).get("function")).get("parameters");
        assertTrue(query.containsKey("cardId") || ((Map<?, ?>) query.get("properties")).containsKey("cardId"));
    }

    @Test
    void specsIncludeWebSearchOnlyWhenAllowed() {
        AgentToolRegistry registry = new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class),
                Mockito.mock(AgentSearchService.class),
                Mockito.mock(AgentProposalService.class),
                Mockito.mock(AgentDevTools.class), json);
        List<Map<String, Object>> specs = registry.specs(true);
        assertEquals(7, specs.size());
        String first = (String) ((Map<?, ?>) specs.get(0).get("function")).get("name");
        assertEquals("web_search", first);
        assertEquals(6, registry.specs(false).size());
    }

    @Test
    void writeToolsOnlyWhenCanWrite() {
        AgentToolRegistry registry = new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class),
                Mockito.mock(AgentSearchService.class),
                Mockito.mock(AgentProposalService.class),
                Mockito.mock(AgentDevTools.class), json);
        // 只读 + 搜索：6 读 + 1 搜索
        assertEquals(7, registry.specs(true, false).size());
        // 可写：6 读 + 3 写 + 搜索 = 10
        var specs = registry.specs(true, true);
        assertEquals(10, specs.size());
        List<String> names = specs.stream()
                .map(item -> (String) ((Map<?, ?>) item.get("function")).get("name"))
                .toList();
        assertTrue(names.contains("propose_add_card"));
        assertTrue(names.contains("propose_update_card"));
        assertTrue(names.contains("propose_create_dashboard"));
    }

    @Test
    void contextSpecsMergeDashboardAndDevTools() {
        AgentDevTools devTools = Mockito.mock(AgentDevTools.class);
        Mockito.when(devTools.specs(Mockito.anyBoolean())).thenReturn(List.of(
                Map.of("type", "function", "function", Map.of(
                        "name", "list_flows", "description", "列出数据流",
                        "parameters", Map.of("type", "object")))));
        AgentToolRegistry registry = new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class),
                Mockito.mock(AgentSearchService.class),
                Mockito.mock(AgentProposalService.class), devTools, json);

        // 管理员 + 编辑页 + 允许搜索：应同时含看板写工具与 ETL 工具
        var ctx = new AgentToolRegistry.AgentContext(1L, 42L, "edit", true, 0L, 7L, "ADMIN", "admin");
        List<String> names = registry.specs(ctx).stream()
                .map(item -> (String) ((Map<?, ?>) item.get("function")).get("name"))
                .toList();
        assertTrue(names.contains("propose_add_card"));
        assertTrue(names.contains("list_flows"));

        // 只读用户：不含任何写工具
        var viewer = new AgentToolRegistry.AgentContext(1L, 42L, "view", false, 0L, 7L, "OPERATOR", "op");
        List<String> viewerNames = registry.specs(viewer).stream()
                .map(item -> (String) ((Map<?, ?>) item.get("function")).get("name"))
                .toList();
        assertFalse(viewerNames.contains("propose_add_card"));
    }

    @Test
    void webSearchRejectedWhenNotAllowed() {
        AgentToolRegistry registry = new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class),
                Mockito.mock(AgentSearchService.class),
                Mockito.mock(AgentProposalService.class),
                Mockito.mock(AgentDevTools.class), json);
        var result = registry.execute("web_search", json.createObjectNode().put("query", "test"),
                new AgentToolRegistry.AgentContext(1L, null, "view", false));
        assertNotNull(result.error());
        assertTrue(result.content().contains("未开启"));
    }

    @Test
    void unknownToolReturnsErrorInsteadOfThrowing() {
        AgentToolRegistry registry = new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class),
                Mockito.mock(AgentSearchService.class),
                Mockito.mock(AgentProposalService.class),
                Mockito.mock(AgentDevTools.class), json);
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
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class),
                Mockito.mock(AgentSearchService.class),
                Mockito.mock(AgentProposalService.class),
                Mockito.mock(AgentDevTools.class), json);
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

    private AgentToolRegistry registry() {
        return new AgentToolRegistry(Mockito.mock(
                com.cdcplatform.service.bi.BiDashboardService.class),
                Mockito.mock(com.cdcplatform.service.bi.BiQueryService.class),
                Mockito.mock(com.cdcplatform.service.dataset.DatasetService.class),
                Mockito.mock(AgentSearchService.class),
                Mockito.mock(AgentProposalService.class),
                Mockito.mock(AgentDevTools.class), json);
    }

    private static List<String> names(List<Map<String, Object>> specs) {
        return specs.stream()
                .map(item -> (String) ((Map<?, ?>) item.get("function")).get("name"))
                .toList();
    }

    /** 通用会话（没有看板上下文）也要能新建看板，但不应出现"改当前看板"的工具。 */
    @Test
    void adminWithoutDashboardCanStillCreateDashboard() {
        var ctx = new AgentToolRegistry.AgentContext(1L, null, null, false, 0L, "ADMIN", "admin");
        List<String> names = names(registry().specs(ctx));
        assertTrue(names.contains("propose_create_dashboard"), "通用会话应能新建看板");
        assertFalse(names.contains("propose_add_card"), "没有看板时不该出现加卡工具");
    }

    /** 编辑页里两个工具都在，但新建工具的描述要提醒优先加到当前看板。 */
    @Test
    void dashboardContextWarnsBeforeCreatingNewDashboard() {
        var ctx = new AgentToolRegistry.AgentContext(1L, 42L, "edit", false, 0L, "ADMIN", "admin");
        List<Map<String, Object>> specs = registry().specs(ctx);
        assertTrue(names(specs).contains("propose_add_card"));
        String description = specs.stream()
                .map(item -> (Map<?, ?>) item.get("function"))
                .filter(fn -> "propose_create_dashboard".equals(fn.get("name")))
                .map(fn -> String.valueOf(fn.get("description")))
                .findFirst().orElse("");
        assertTrue(description.contains("propose_add_card"), "有看板时新建工具要引导回加卡");
    }

    /** 非管理员没有任何写工具。 */
    @Test
    void operatorGetsNoDashboardWriteTools() {
        var ctx = new AgentToolRegistry.AgentContext(2L, 42L, "edit", false, 0L, "OPERATOR", "op");
        List<String> names = names(registry().specs(ctx));
        assertFalse(names.contains("propose_add_card"));
        assertFalse(names.contains("propose_create_dashboard"));
    }
}
