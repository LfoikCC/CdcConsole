package com.cdcplatform.service.bi;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 字段类型 → 角色/聚合/图型的推荐规则。 */
class BiChartAdvisorTest {

    @Test
    void numericAndTimeDetection() {
        assertThat(BiChartAdvisor.numeric("DECIMAL(18,2)")).isTrue();
        assertThat(BiChartAdvisor.numeric("BIGINT")).isTrue();
        assertThat(BiChartAdvisor.numeric("VARCHAR(32)")).isFalse();
        assertThat(BiChartAdvisor.timeLike("TIMESTAMP")).isTrue();
        assertThat(BiChartAdvisor.timeLike("DATE")).isTrue();
        assertThat(BiChartAdvisor.timeLike("VARCHAR(32)")).isFalse();
    }

    @Test
    void roleFollowsDataType() {
        assertThat(BiChartAdvisor.roleOf("DECIMAL(18,2)")).isEqualTo("metric");
        assertThat(BiChartAdvisor.roleOf("VARCHAR(32)")).isEqualTo("dimension");
    }

    @Test
    void suggestedAggByColumnName() {
        assertThat(BiChartAdvisor.suggestedAgg("销售额", "DECIMAL(18,2)")).isEqualTo("SUM");
        assertThat(BiChartAdvisor.suggestedAgg("平均单价", "DECIMAL(18,2)")).isEqualTo("AVG");
        assertThat(BiChartAdvisor.suggestedAgg("订单号", "VARCHAR(64)")).isEqualTo("COUNT_DISTINCT");
        assertThat(BiChartAdvisor.suggestedAgg("地区", "VARCHAR(32)")).isEqualTo("COUNT");
    }

    @Test
    void recommendTypeMatrix() {
        assertThat(BiChartAdvisor.recommendType(0, 1, false, false)).isEqualTo("kpi");
        assertThat(BiChartAdvisor.recommendType(1, 1, true, false)).isEqualTo("line");
        assertThat(BiChartAdvisor.recommendType(1, 1, false, false)).isEqualTo("bar");
        assertThat(BiChartAdvisor.recommendType(1, 1, false, true)).isEqualTo("pie");
        assertThat(BiChartAdvisor.recommendType(1, 2, false, false)).isEqualTo("scatter");
        assertThat(BiChartAdvisor.recommendType(1, 3, false, false)).isEqualTo("stack");
        assertThat(BiChartAdvisor.recommendType(2, 1, false, false)).isEqualTo("table");
    }
}
