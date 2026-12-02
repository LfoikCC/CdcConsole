package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentProposal;
import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.model.bi.BiDashboard;
import com.cdcplatform.service.bi.BiDashboardService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 提案执行：追加卡片并调用 saveCards，版本基线必须透传。 */
class AgentWriteServiceTest {

    private BiDashboardService dashboards;
    private AgentWriteService service;

    @BeforeEach
    void setUp() {
        dashboards = Mockito.mock(BiDashboardService.class);
        service = new AgentWriteService(dashboards,
                org.mockito.Mockito.mock(com.cdcplatform.repository.DevFlowRepository.class),
                org.mockito.Mockito.mock(com.cdcplatform.service.dev.DevGraphValidator.class),
                org.mockito.Mockito.mock(com.cdcplatform.service.dev.DevFlowChainGuard.class),
                new ObjectMapper());
    }

    private AgentProposal proposal(String kind, String argsJson) {
        return new AgentProposal(9L, 100L, 7L, 1L, "tool", kind, "DASHBOARD", 42L, 3,
                argsJson, "{}", "PENDING", null, null, "admin", null, null, null, null);
    }

    @Test
    void addCardsAppendsAndSavesWithBaseVersion() {
        BiCard existing = new BiCard(1L, "bar", "旧卡", 10L, 0, 0, 6, 8, Map.of());
        BiDashboard dashboard = Mockito.mock(BiDashboard.class);
        Mockito.when(dashboard.version()).thenReturn(3);
        Mockito.when(dashboards.draft(42L))
                .thenReturn(new BiDashboardService.Detail(dashboard, List.of(existing)));
        Mockito.when(dashboards.saveCards(Mockito.eq(42L), Mockito.eq(3), Mockito.anyList()))
                .thenReturn(new BiDashboardService.SaveResult(4, List.of(existing,
                        new BiCard(2L, "bar", "新卡", 10L, 0, 8, 6, 8, Map.of()))));

        var result = service.execute(proposal("DASHBOARD_ADD_CARD",
                "{\"dashboardId\":42,\"baseVersion\":3,\"cards\":["
                        + "{\"type\":\"bar\",\"title\":\"新卡\",\"datasetId\":10,\"config\":{},"
                        + "\"layout\":{\"x\":0,\"y\":8,\"w\":6,\"h\":8}}]}"), "admin");

        assertThat(result).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) result;
        assertThat(out.get("version")).isEqualTo(4);
        Mockito.verify(dashboards).saveCards(Mockito.eq(42L), Mockito.eq(3),
                Mockito.argThat(list -> list.size() == 2));
    }

    @Test
    void updateCardReplacesMatchingCard() {
        BiCard existing = new BiCard(5L, "bar", "旧卡", 10L, 0, 0, 6, 8, Map.of());
        BiDashboard dashboard = Mockito.mock(BiDashboard.class);
        Mockito.when(dashboard.version()).thenReturn(2);
        Mockito.when(dashboards.draft(42L))
                .thenReturn(new BiDashboardService.Detail(dashboard, List.of(existing)));
        Mockito.when(dashboards.saveCards(Mockito.eq(42L), Mockito.eq(2), Mockito.anyList()))
                .thenReturn(new BiDashboardService.SaveResult(3, List.of(existing)));

        service.execute(proposal("DASHBOARD_UPDATE_CARD",
                "{\"dashboardId\":42,\"baseVersion\":2,\"cardId\":5,\"card\":"
                        + "{\"type\":\"kpi\",\"title\":\"新指标\",\"datasetId\":10,\"config\":{}}}"), "admin");

        Mockito.verify(dashboards).saveCards(Mockito.eq(42L), Mockito.eq(2),
                Mockito.argThat(list -> list.size() == 1 && "kpi".equals(list.get(0).type())
                        && "新指标".equals(list.get(0).title()) && list.get(0).id() == 5L));
    }

    /** 模型给了与已有卡片重叠的坐标时，落库前必须重排到空位。 */
    @Test
    void overlappingLayoutIsRepositioned() {
        BiCard existing = new BiCard(1L, "bar", "旧卡", 10L, 0, 0, 6, 8, Map.of());
        BiDashboard dashboard = Mockito.mock(BiDashboard.class);
        Mockito.when(dashboard.version()).thenReturn(1);
        Mockito.when(dashboards.draft(42L))
                .thenReturn(new BiDashboardService.Detail(dashboard, List.of(existing)));
        Mockito.when(dashboards.saveCards(Mockito.eq(42L), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(new BiDashboardService.SaveResult(2, List.of(existing)));

        service.execute(proposal("DASHBOARD_ADD_CARD",
                "{\"dashboardId\":42,\"baseVersion\":1,\"cards\":["
                        + "{\"type\":\"bar\",\"title\":\"新卡\",\"datasetId\":10,\"config\":{},"
                        + "\"layout\":{\"x\":0,\"y\":0,\"w\":6,\"h\":8}}]}"), "admin");

        Mockito.verify(dashboards).saveCards(Mockito.eq(42L), Mockito.eq(1),
                Mockito.argThat(list -> list.size() == 2
                        && list.get(1).x() == 6 && list.get(1).y() == 0));
    }

    /** 图表卡不能被 limit 截断：模型给的 limit 在落库前要清掉。 */
    @Test
    void limitIsStrippedOnWrite() {
        BiDashboard dashboard = Mockito.mock(BiDashboard.class);
        Mockito.when(dashboard.version()).thenReturn(1);
        Mockito.when(dashboards.draft(42L))
                .thenReturn(new BiDashboardService.Detail(dashboard, List.of()));
        Mockito.when(dashboards.saveCards(Mockito.eq(42L), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(new BiDashboardService.SaveResult(2, List.of()));

        service.execute(proposal("DASHBOARD_ADD_CARD",
                "{\"dashboardId\":42,\"baseVersion\":1,\"cards\":["
                        + "{\"type\":\"bar\",\"title\":\"新卡\",\"datasetId\":10,"
                        + "\"config\":{\"limit\":1}}]}"), "admin");

        Mockito.verify(dashboards).saveCards(Mockito.eq(42L), Mockito.eq(1),
                Mockito.argThat(list -> list.size() == 1
                        && !list.get(0).config().containsKey("limit")));
    }

    /** 多个提案连续确认：第二个提案的 baseVersion 已过期，也要能成功追加。 */
    @Test
    void staleBaseVersionStillAppends() {
        BiCard existing = new BiCard(1L, "kpi", "旧卡", 10L, 0, 0, 3, 6, Map.of());
        BiDashboard dashboard = Mockito.mock(BiDashboard.class);
        // 提案里写的是 1，但当前看板已经是 5（前一个提案已确认过）
        Mockito.when(dashboard.version()).thenReturn(5);
        Mockito.when(dashboards.draft(42L))
                .thenReturn(new BiDashboardService.Detail(dashboard, List.of(existing)));
        Mockito.when(dashboards.saveCards(Mockito.eq(42L), Mockito.eq(5), Mockito.anyList()))
                .thenReturn(new BiDashboardService.SaveResult(6, List.of(existing)));

        service.execute(proposal("DASHBOARD_ADD_CARD",
                "{\"dashboardId\":42,\"baseVersion\":1,\"cards\":["
                        + "{\"type\":\"bar\",\"title\":\"第二张\",\"datasetId\":10,\"config\":{}}]}"), "admin");

        Mockito.verify(dashboards).saveCards(Mockito.eq(42L), Mockito.eq(5),
                Mockito.argThat(list -> list.size() == 2));
    }

    /** 提案里带了看板筛选器，要和卡片在同一个事务里一起落库。 */
    @Test
    void addCardsAlsoSavesDashboardFilters() {
        BiDashboard dashboard = Mockito.mock(BiDashboard.class);
        Mockito.when(dashboard.version()).thenReturn(1);
        Mockito.when(dashboards.draft(42L))
                .thenReturn(new BiDashboardService.Detail(dashboard, List.of()));
        Mockito.when(dashboards.saveCards(Mockito.eq(42L), Mockito.eq(1), Mockito.anyList()))
                .thenReturn(new BiDashboardService.SaveResult(2, List.of()));

        service.execute(proposal("DASHBOARD_ADD_CARD",
                "{\"dashboardId\":42,\"baseVersion\":1,\"cards\":["
                        + "{\"type\":\"bar\",\"title\":\"图\",\"datasetId\":10,\"config\":{}}],"
                        + "\"dashboardFilters\":[{\"datasetId\":10,\"column\":\"ZRQ\","
                        + "\"name\":\"日期\",\"type\":\"date\",\"from\":\"\",\"to\":\"\"}]}"), "admin");

        Mockito.verify(dashboards).saveFilters(Mockito.eq(42L), Mockito.argThat(list ->
                list.size() == 1 && "ZRQ".equals(list.get(0).get("column"))));
    }

    @Test
    void unknownCardFails() {
        BiDashboard dashboard = Mockito.mock(BiDashboard.class);
        Mockito.when(dashboard.version()).thenReturn(1);
        Mockito.when(dashboards.draft(42L))
                .thenReturn(new BiDashboardService.Detail(dashboard, List.of()));

        assertThatThrownBy(() -> service.execute(proposal("DASHBOARD_UPDATE_CARD",
                "{\"dashboardId\":42,\"baseVersion\":1,\"cardId\":99,\"card\":{\"type\":\"bar\"}}"), "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("卡片不存在");
    }
}
