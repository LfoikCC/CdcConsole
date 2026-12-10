package com.cdcplatform.repository;

import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.model.dataset.Dataset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 卡片 id 的稳定性。
 *
 * <p>卡片 id 是看板筛选器 {@code filters[].cardIds} 的唯一引用方式。以前保存看板是
 * 「删光重插」，每次调布局都换一批新 id，筛选器的「指定卡片」就全部指向已删除的行，
 * 表现为「筛了但数字没变」。这里把 id 稳定性钉死。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:bi-dashboard-card-id-test;DB_CLOSE_DELAY=-1"
})
class BiDashboardRepositoryTest {

    @Autowired
    BiDashboardRepository dashboards;
    @Autowired
    DatasetRepository datasets;

    /** 卡片对 dataset_id 有外键，测试里得先有一份数据集。 */
    private static long datasetId;

    @BeforeEach
    void ensureDataset() {
        if (datasetId != 0) return;
        datasetId = datasets.create(new Dataset(null, "test-ds", "", "EXTRACT", null, null, null, null,
                null, "t_test_ds", 0, 1, "READY", "test", null, null, null), List.of());
    }

    private static BiCard card(Long id, String type, int x) {
        return new BiCard(id, type, type, datasetId, x, 0, 6, 8, Map.of());
    }

    @Test
    void savingKeepsExistingCardIds() {
        long dashboardId = dashboards.create("id stability", "", "test", null);

        List<BiCard> first = dashboards.replaceCards(dashboardId, List.of(
                card(null, "bar", 0),
                card(null, "pie", 6)));
        assertThat(first).hasSize(2);
        long barId = first.get(0).id();
        long pieId = first.get(1).id();
        assertThat(barId).isPositive();
        assertThat(pieId).isNotEqualTo(barId);

        // 再存一次（用户拖了一下位置）：id 必须原样保留
        List<BiCard> second = dashboards.replaceCards(dashboardId, List.of(
                card(barId, "bar", 0),
                card(pieId, "pie", 6)));
        assertThat(second).extracting(BiCard::id).containsExactly(barId, pieId);
        assertThat(dashboards.cards(dashboardId)).extracting(BiCard::id)
                .containsExactly(barId, pieId);
    }

    @Test
    void removingOneCardOnlyDropsThatCard() {
        long dashboardId = dashboards.create("card removal", "", "test", null);
        List<BiCard> initial = dashboards.replaceCards(dashboardId, List.of(
                card(null, "bar", 0),
                card(null, "pie", 6),
                card(null, "table", 0)));
        long keepA = initial.get(0).id();
        long drop = initial.get(1).id();
        long keepB = initial.get(2).id();

        List<BiCard> saved = dashboards.replaceCards(dashboardId, List.of(
                card(keepA, "bar", 0),
                card(keepB, "table", 0)));

        assertThat(saved).extracting(BiCard::id).containsExactly(keepA, keepB);
        assertThat(dashboards.cards(dashboardId)).extracting(BiCard::id)
                .as("被删掉的卡片不能残留").containsExactly(keepA, keepB)
                .doesNotContain(drop);
    }

    @Test
    void newCardGetsFreshIdAndForeignIdIsReassigned() {
        long mine = dashboards.create("mine", "", "test", null);
        long other = dashboards.create("other", "", "test", null);
        long foreignCard = dashboards.replaceCards(other, List.of(card(null, "bar", 0))).get(0).id();

        List<BiCard> saved = dashboards.replaceCards(mine, List.of(
                card(null, "bar", 0),
                // 前端误传了别的看板的卡片 id：不能把那张卡偷过来
                card(foreignCard, "pie", 6)));

        assertThat(saved).extracting(BiCard::id).doesNotContain(foreignCard);
        assertThat(saved.get(1).id()).isPositive();
        assertThat(dashboards.cards(other)).extracting(BiCard::id).containsExactly(foreignCard);
    }
}
