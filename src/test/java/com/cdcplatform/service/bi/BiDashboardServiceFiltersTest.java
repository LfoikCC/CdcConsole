package com.cdcplatform.service.bi;

import com.cdcplatform.model.bi.BiCard;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 筛选器「指定卡片」范围的自愈。
 *
 * <p>老版本保存看板是删光重插，卡片 id 每次都会换。筛选器里的 cardIds 于是指向
 * 已删除的行，界面上筛了、数字却不变。读取时按当前卡片列表修正，不能靠用户重新配。
 */
class BiDashboardServiceFiltersTest {

    private static BiCard card(long id) {
        return new BiCard(id, "bar", "bar", 1L, 0, 0, 6, 8, Map.of());
    }

    private static Map<String, Object> scoped(List<Object> cardIds) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("type", "date");
        filter.put("datasetId", 1);
        filter.put("column", "updated_at");
        filter.put("scope", "cards");
        filter.put("cardIds", cardIds);
        return filter;
    }

    @Test
    void dropsIdsThatNoLongerExist() {
        List<BiCard> cards = List.of(card(200), card(201));
        var repaired = BiDashboardService.repairFilterCardIds(List.of(scoped(List.of(101, 200))), cards);

        assertThat(repaired.get(0).get("scope")).isEqualTo("cards");
        assertThat(repaired.get(0).get("cardIds")).isEqualTo(List.of(200));
    }

    @Test
    void fallsBackToWholeDatasetWhenEveryIdIsStale() {
        // 用户遇到的实际场景：卡片 7721-7727 被重建成 7728-7734
        List<BiCard> cards = List.of(card(7728), card(7729));
        var repaired = BiDashboardService.repairFilterCardIds(
                List.of(scoped(List.of(7721, 7722, 7723))), cards);

        assertThat(repaired.get(0).get("scope")).isEqualTo("dataset");
        assertThat(repaired.get(0).get("cardIds")).isEqualTo(List.of());
    }

    @Test
    void leavesHealthyFiltersUntouched() {
        List<BiCard> cards = List.of(card(200), card(201));
        Map<String, Object> whole = scoped(List.of(200, 201));
        Map<String, Object> datasetWide = new LinkedHashMap<>(scoped(List.of()));
        datasetWide.put("scope", "dataset");

        var repaired = BiDashboardService.repairFilterCardIds(List.of(whole, datasetWide), cards);

        assertThat(repaired.get(0)).isSameAs(whole);
        assertThat(repaired.get(1)).isSameAs(datasetWide);
    }

    @Test
    void handlesEmptyInput() {
        assertThat(BiDashboardService.repairFilterCardIds(null, List.of())).isNull();
        assertThat(BiDashboardService.repairFilterCardIds(List.of(), List.of())).isEmpty();
        // 看板还没有卡片：指定卡片全部失效，退回整数据集
        var repaired = BiDashboardService.repairFilterCardIds(List.of(scoped(List.of(1))), List.of());
        assertThat(repaired.get(0).get("scope")).isEqualTo("dataset");
    }
}
