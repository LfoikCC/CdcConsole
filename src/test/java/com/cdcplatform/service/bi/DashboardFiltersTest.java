package com.cdcplatform.service.bi;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 看板筛选器 → 查询条件的翻译。
 *
 * <p>规则必须和前端 biFilters.js 的 filterConditions 保持一致，两边任一改动都要同步这里的断言。
 */
class DashboardFiltersTest {

    private static Map<String, Object> filter(String type, String column) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", type);
        map.put("datasetId", 7);
        map.put("column", column);
        return map;
    }

    private static Map<String, Object> condition(String column, String op, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("column", column);
        map.put("op", op);
        map.put("value", value);
        return map;
    }

    @Test
    void selectBecomesInAndExcludeBecomesNotIn() {
        Map<String, Object> select = filter("select", "status");
        select.put("values", List.of("已完成", "处理中"));
        assertThat(DashboardFilters.conditionsOf(select))
                .containsExactly(condition("status", "IN", List.of("已完成", "处理中")));

        select.put("exclude", true);
        assertThat(DashboardFilters.conditionsOf(select))
                .containsExactly(condition("status", "NOT IN", List.of("已完成", "处理中")));

        // 没勾任何值：不过滤，不能把卡片筛成空表
        select.put("values", List.of());
        assertThat(DashboardFilters.conditionsOf(select)).isEmpty();
    }

    @Test
    void singleSelectKeepsOnlyTheFirstValue() {
        Map<String, Object> single = filter("select", "status");
        single.put("multiple", false);
        single.put("values", List.of("已完成", "处理中", "作废"));
        assertThat(DashboardFilters.conditionsOf(single))
                .containsExactly(condition("status", "IN", List.of("已完成")));

        single.put("multiple", true);
        assertThat(DashboardFilters.conditionsOf(single))
                .containsExactly(condition("status", "IN", List.of("已完成", "处理中", "作废")));
    }

    @Test
    void conditionAddsWildcards() {
        Map<String, Object> base = filter("condition", "customer_name");

        base.put("op", "CONTAINS");
        base.put("keyword", "张");
        assertThat(DashboardFilters.conditionsOf(base))
                .containsExactly(condition("customer_name", "LIKE", "%张%"));

        base.put("op", "NOT_CONTAINS");
        assertThat(DashboardFilters.conditionsOf(base))
                .containsExactly(condition("customer_name", "NOT LIKE", "%张%"));

        base.put("op", "STARTS");
        assertThat(DashboardFilters.conditionsOf(base))
                .containsExactly(condition("customer_name", "LIKE", "张%"));

        base.put("op", "ENDS");
        assertThat(DashboardFilters.conditionsOf(base))
                .containsExactly(condition("customer_name", "LIKE", "%张"));

        base.put("op", "=");
        assertThat(DashboardFilters.conditionsOf(base))
                .containsExactly(condition("customer_name", "=", "张"));

        // 空关键词不参与过滤
        base.put("keyword", "  ");
        assertThat(DashboardFilters.conditionsOf(base)).isEmpty();
    }

    @Test
    void rangeKeepsNullForTheOpenEnd() {
        Map<String, Object> range = filter("range", "amount");
        range.put("valueOp", "BETWEEN");
        range.put("from", "100");
        range.put("to", "");
        assertThat(DashboardFilters.conditionsOf(range))
                .containsExactly(condition("amount", "BETWEEN", java.util.Arrays.asList("100", null)));

        range.put("valueOp", ">");
        range.put("to", null);
        assertThat(DashboardFilters.conditionsOf(range))
                .containsExactly(condition("amount", ">", "100"));

        range.put("valueOp", "IS NULL");
        assertThat(DashboardFilters.conditionsOf(range))
                .containsExactly(condition("amount", "IS NULL", null));

        range.put("valueOp", "BETWEEN");
        range.put("from", "");
        assertThat(DashboardFilters.conditionsOf(range)).isEmpty();
    }

    /**
     * 快捷日期区间（quick）和日期同构：前端按当天把周期算成 from/to 再传过来，
     * 后端只认起止。周期算法只在前端有一份，两边各算一次必然对不齐。
     */
    @Test
    void quickRangeUsesTheDatesSentByTheClient() {
        Map<String, Object> quick = filter("quick", "updated_at");
        quick.put("quick", "last30");
        quick.put("valueOp", "BETWEEN");
        quick.put("from", "2026-11-07");
        quick.put("to", "2026-12-06");

        assertThat(DashboardFilters.conditionsOf(quick))
                .containsExactly(condition("updated_at", "BETWEEN",
                        java.util.Arrays.asList("2026-11-07", "2026-12-06")));

        // 没选周期：前端传空起止，不参与过滤
        quick.put("from", "");
        quick.put("to", "");
        assertThat(DashboardFilters.conditionsOf(quick)).isEmpty();
    }

    @Test
    void comboDropsUnfinishedRows() {
        Map<String, Object> combo = filter("combo", "");
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("column", "customer_name");
        empty.put("op", "CONTAINS");
        empty.put("value", "");
        combo.put("conditions", List.of(
                condition("status", "=", "已完成"),
                empty,
                condition("customer_name", "STARTS", "张")));

        assertThat(DashboardFilters.conditionsOf(combo)).containsExactly(
                condition("status", "=", "已完成"),
                condition("customer_name", "LIKE", "张%"));
    }

    @Test
    void appliesToRespectsDatasetAndScope() {
        Map<String, Object> select = filter("select", "status");
        select.put("values", List.of("已完成"));

        assertThat(DashboardFilters.appliesTo(select, 7L, 101L)).isTrue();
        assertThat(DashboardFilters.appliesTo(select, 8L, 101L)).isFalse();

        select.put("scope", "cards");
        select.put("cardIds", List.of(101, 102));
        assertThat(DashboardFilters.appliesTo(select, 7L, 101L)).isTrue();
        assertThat(DashboardFilters.appliesTo(select, 7L, 103L)).isFalse();
        // 还没保存的新卡没有 id，不能命中「指定卡片」
        assertThat(DashboardFilters.appliesTo(select, 7L, null)).isFalse();
    }

    /**
     * 卡片被删了重建（AI 重新生成看板、手动删卡加卡）后，筛选器里存的是旧 id，
     * 永远匹配不上。这时不能整条筛选静默失效——要退回「同数据集全部卡片」。
     */
    @Test
    void emptyCardIdsFallsBackToWholeDataset() {
        Map<String, Object> scoped = filter("select", "status");
        scoped.put("values", List.of("已完成"));
        scoped.put("scope", "cards");
        scoped.put("cardIds", List.of());

        assertThat(DashboardFilters.appliesTo(scoped, 7L, 101L)).isTrue();
        assertThat(DashboardFilters.appliesTo(scoped, 7L, 999L)).isTrue();
        // 数据集不同仍然不命中
        assertThat(DashboardFilters.appliesTo(scoped, 8L, 101L)).isFalse();

        // 字段缺失（老数据）同样按整数据集处理
        scoped.remove("cardIds");
        assertThat(DashboardFilters.appliesTo(scoped, 7L, 101L)).isTrue();
    }

    @Test
    void conditionsCollectsOnlyMatchingFilters() {
        Map<String, Object> mine = filter("select", "status");
        mine.put("values", List.of("已完成"));
        Map<String, Object> otherDataset = filter("condition", "name");
        otherDataset.put("datasetId", 8);
        otherDataset.put("keyword", "张");
        Map<String, Object> otherCard = filter("select", "status");
        otherCard.put("values", List.of("作废"));
        otherCard.put("scope", "cards");
        otherCard.put("cardIds", List.of(999));

        assertThat(DashboardFilters.conditions(List.of(mine, otherDataset, otherCard), 7L, 101L))
                .containsExactly(condition("status", "IN", List.of("已完成")));
    }

    /**
     * 联动映射：同一个筛选器接到别的数据集的卡片上时，条件里的列名要换成那个数据集的字段。
     * 这一层是以后接全局参数（参数名 → 字段）的落点，必须先钉死。
     */
    @Test
    void linksResolveColumnPerDataset() {
        Map<String, Object> filter = filter("select", "status");
        filter.put("values", List.of("已完成"));
        filter.put("links", List.of(
                Map.of("datasetId", 7, "column", "status"),
                Map.of("datasetId", 8, "column", "order_status")));

        assertThat(DashboardFilters.columnFor(filter, 7L)).isEqualTo("status");
        assertThat(DashboardFilters.columnFor(filter, 8L)).isEqualTo("order_status");
        assertThat(DashboardFilters.columnFor(filter, 9L)).isEmpty();

        assertThat(DashboardFilters.conditionsOf(filter, 7L))
                .containsExactly(condition("status", "IN", List.of("已完成")));
        assertThat(DashboardFilters.conditionsOf(filter, 8L))
                .containsExactly(condition("order_status", "IN", List.of("已完成")));
        // 没链上的数据集：不产生条件，也不作用于它的卡片
        assertThat(DashboardFilters.conditionsOf(filter, 9L)).isEmpty();
        assertThat(DashboardFilters.appliesTo(filter, 9L, 105L)).isFalse();

        assertThat(DashboardFilters.appliesTo(filter, 8L, 103L)).isTrue();
        assertThat(DashboardFilters.conditions(List.of(filter), 8L, 103L))
                .containsExactly(condition("order_status", "IN", List.of("已完成")));
    }

    @Test
    void linksWithBlankColumnDoNotApply() {
        Map<String, Object> filter = filter("select", "status");
        filter.put("values", List.of("A"));
        filter.put("links", List.of(Map.of("datasetId", 8, "column", " ")));

        assertThat(DashboardFilters.appliesTo(filter, 8L, 103L)).isFalse();
        assertThat(DashboardFilters.conditionsOf(filter, 8L)).isEmpty();
    }
}
