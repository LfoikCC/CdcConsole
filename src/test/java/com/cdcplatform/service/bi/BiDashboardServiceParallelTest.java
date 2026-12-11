package com.cdcplatform.service.bi;

import com.cdcplatform.config.BiProperties;
import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.model.bi.BiDashboard;
import com.cdcplatform.repository.BiDashboardRepository;
import com.cdcplatform.repository.DatasetRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 看板并行取数：一张卡连不上坏数据源，不能拖垮其它卡、更不能占住请求线程拖垮所有页面。
 */
class BiDashboardServiceParallelTest {

    private static BiDashboard dashboard() {
        return new BiDashboard(1L, "测试看板", "", "DRAFT", 1, "admin",
                OffsetDateTime.now(), OffsetDateTime.now(), null, 2, null, List.of());
    }

    private static BiCard card(long id) {
        return new BiCard(id, "bar", "卡片" + id, 10L, 0, 0, 6, 8, Map.of());
    }

    private static BiQueryService.Result result() {
        return BiQueryService.Result.plain(List.of("x"), List.of(List.of(1)), false, 1);
    }

    @Test
    void slowCardDoesNotBlockFastCard() {
        BiDashboardRepository dashboards = Mockito.mock(BiDashboardRepository.class);
        DatasetRepository datasets = Mockito.mock(DatasetRepository.class);
        BiQueryService query = Mockito.mock(BiQueryService.class);
        BiProperties props = new BiProperties();

        Mockito.when(dashboards.dashboard(1L)).thenReturn(dashboard());
        // 用不同 datasetId 区分快慢卡，避免依赖 Mockito 调用序
        BiCard slow = new BiCard(1L, "bar", "慢卡", 11L, 0, 0, 6, 8, Map.of());
        BiCard fast = new BiCard(2L, "bar", "快卡", 12L, 0, 0, 6, 8, Map.of());
        Mockito.when(dashboards.cards(1L)).thenReturn(List.of(slow, fast));
        // 卡片 11 慢（模拟连不上源库前的等待），卡片 12 立即返回
        Mockito.when(query.query(Mockito.eq(11L), Mockito.any())).thenAnswer(inv -> {
            Thread.sleep(1500);
            return result();
        });
        Mockito.when(query.query(Mockito.eq(12L), Mockito.any())).thenReturn(result());

        long started = System.currentTimeMillis();
        var data = service(dashboards, datasets, query, props).data(1L, true);
        long elapsed = System.currentTimeMillis() - started;

        // 并行执行：总耗时接近慢卡（1.5s），而非两卡叠加
        assertThat(elapsed).isLessThan(2500);
        assertThat(data.cards()).hasSize(2);
        assertThat(data.cards()).allMatch(c -> c.ok());
    }

    @Test
    void overallTimeoutMarksStuckCardFailedWithoutLosingOthers() {
        BiDashboardRepository dashboards = Mockito.mock(BiDashboardRepository.class);
        DatasetRepository datasets = Mockito.mock(DatasetRepository.class);
        BiQueryService query = Mockito.mock(BiQueryService.class);
        BiProperties props = new BiProperties();
        props.setDashboardTimeoutSeconds(1);

        Mockito.when(dashboards.dashboard(1L)).thenReturn(dashboard());
        BiCard stuck = new BiCard(1L, "bar", "卡死", 11L, 0, 0, 6, 8, Map.of());
        BiCard fast = new BiCard(2L, "bar", "快卡", 12L, 0, 0, 6, 8, Map.of());
        Mockito.when(dashboards.cards(1L)).thenReturn(List.of(stuck, fast));
        Mockito.when(query.query(Mockito.eq(11L), Mockito.any())).thenAnswer(inv -> {
            Thread.sleep(10_000);
            return result();
        });
        Mockito.when(query.query(Mockito.eq(12L), Mockito.any())).thenReturn(result());

        long started = System.currentTimeMillis();
        var data = service(dashboards, datasets, query, props).data(1L, true);
        long elapsed = System.currentTimeMillis() - started;

        // 整板 1 秒超时：快卡正常出数，卡死的被标失败，页面很快拿到了结果
        assertThat(elapsed).isLessThan(5000);
        assertThat(data.cards()).hasSize(2);
        assertThat(data.cards().get(0).ok()).isFalse();
        assertThat(data.cards().get(0).error()).contains("超时");
        assertThat(data.cards().get(1).ok()).isTrue();
    }

    private static BiDashboardService service(BiDashboardRepository dashboards, DatasetRepository datasets,
                                               BiQueryService query, BiProperties props) {
        return new BiDashboardService(dashboards, datasets, query, props);
    }
}
