package com.cdcplatform.service.bi;

import com.cdcplatform.model.bi.BiCard;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 卡片规则：各类型的维度/度量约束、布局、字段存在性。 */
class BiCardRulesTest {

    private static BiCard card(String type, Long datasetId, int x, int y, int w, int h,
                               Map<String, Object> config) {
        return new BiCard(null, type, "t", datasetId, x, y, w, h, config);
    }

    private static Map<String, Object> config(List<String> dims, List<String[]> metrics) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("dimensions", dims.stream().map(d -> Map.of("column", d)).toList());
        config.put("metrics", metrics.stream()
                .map(m -> Map.of("column", m[0], "agg", m[1])).toList());
        return config;
    }

    private static List<String[]> metrics(String... pairs) {
        List<String[]> list = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) list.add(new String[]{pairs[i], pairs[i + 1]});
        return list;
    }

    @Test
    void kpiNeedsExactlyOneMetric() {
        assertThat(BiCardRules.validate(
                card("kpi", 1L, 0, 0, 3, 6, config(List.of(), metrics("金额", "SUM"))), null))
                .isEmpty();
        assertThat(BiCardRules.validate(
                card("kpi", 1L, 0, 0, 3, 6, config(List.of(), metrics("金额", "SUM", "数量", "SUM"))), null))
                .anyMatch(e -> e.contains("需要一个度量"));
    }

    @Test
    void pieNeedsOneDimensionOneMetric() {
        assertThat(BiCardRules.validate(
                card("pie", 1L, 0, 0, 4, 8, config(List.of("地区"), metrics("金额", "SUM"))), null))
                .isEmpty();
        assertThat(BiCardRules.validate(
                card("pie", 1L, 0, 0, 4, 8, config(List.of("地区"), metrics("金额", "SUM", "数量", "SUM"))), null))
                .anyMatch(e -> e.contains("一个维度和一个度量"));
    }

    @Test
    void axisChartAllowsUpToFourMetrics() {
        assertThat(BiCardRules.validate(
                card("bar", 1L, 0, 0, 6, 8,
                        config(List.of("地区"), metrics("a", "SUM", "b", "SUM", "c", "SUM", "d", "SUM"))), null))
                .isEmpty();
        assertThat(BiCardRules.validate(
                card("bar", 1L, 0, 0, 6, 8,
                        config(List.of("地区"), metrics("a", "SUM", "b", "SUM", "c", "SUM", "d", "SUM", "e", "SUM"))), null))
                .anyMatch(e -> e.contains("1-4 个度量"));
    }

    @Test
    void scatterNeedsExactlyTwoMetrics() {
        assertThat(BiCardRules.validate(
                card("scatter", 1L, 0, 0, 6, 8, config(List.of("地区"), metrics("a", "SUM", "b", "SUM"))), null))
                .isEmpty();
        assertThat(BiCardRules.validate(
                card("scatter", 1L, 0, 0, 6, 8, config(List.of("地区"), metrics("a", "SUM"))), null))
                .anyMatch(e -> e.contains("两个度量"));
    }

    @Test
    void tableLimitsTotalFields() {
        List<String> dims = new ArrayList<>();
        for (int i = 0; i < 51; i += 1) dims.add("c" + i);
        assertThat(BiCardRules.validate(card("table", 1L, 0, 0, 8, 8,
                config(dims, metrics())), null))
                .anyMatch(e -> e.contains("最多 50 个字段"));
    }

    @Test
    void textCardNeedsNoDataset() {
        Map<String, Object> config = Map.of("text", "说明文字");
        assertThat(BiCardRules.validate(card("text", null, 0, 0, 6, 4, config), null)).isEmpty();
    }

    @Test
    void layoutOutOfRangeIsRejected() {
        assertThat(BiCardRules.validate(
                card("bar", 1L, 0, 0, 13, 8, config(List.of("地区"), metrics("金额", "SUM"))), null))
                .anyMatch(e -> e.contains("布局") || e.contains("宽度"));
    }

    @Test
    void unknownColumnIsRejected() {
        var errors = BiCardRules.validate(
                card("bar", 1L, 0, 0, 6, 8, config(List.of("不存在的列"), metrics("金额", "SUM"))),
                Set.of("地区", "金额"));
        assertThat(errors).anyMatch(e -> e.contains("不存在的字段"));
    }

    @Test
    void unknownTypeIsRejected() {
        assertThat(BiCardRules.validate(card("radar", 1L, 0, 0, 6, 8, Map.of()), null))
                .anyMatch(e -> e.contains("未知的卡片类型"));
    }

    @Test
    void chartsAreNotTruncatedByLimit() {
        // 图表/表格一律不设 limit：截断会让分组结果不完整，属于数据错误
        assertThat(BiCardRules.normalizeConfig("bar", Map.of())).doesNotContainKey("limit");
        assertThat(BiCardRules.normalizeConfig("table", Map.of())).doesNotContainKey("limit");
        assertThat(BiCardRules.normalizeConfig("bar", Map.of("limit", 1))).doesNotContainKey("limit");
        assertThat(BiCardRules.normalizeConfig("bar", Map.of("limit", 500))).doesNotContainKey("limit");
    }

    @Test
    void kpiAndTextKeepSingleRow() {
        assertThat(BiCardRules.normalizeConfig("kpi", Map.of()).get("limit")).isEqualTo(1);
        assertThat(BiCardRules.normalizeConfig("text", Map.of()).get("limit")).isEqualTo(1);
        assertThat(BiCardRules.normalizeConfig("kpi", Map.of("limit", 500)).get("limit")).isEqualTo(1);
    }

    @Test
    void filtersSurviveNormalization() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("dimensions", List.of(Map.of("column", "ZDL")));
        config.put("filters", List.of(Map.of("column", "ZRQ", "op", ">=", "value", "2026-09-01")));
        Map<String, Object> normalized = BiCardRules.normalizeConfig("bar", config);
        assertThat(normalized).containsKey("filters");
        assertThat(normalized).doesNotContainKey("limit");
    }
}
