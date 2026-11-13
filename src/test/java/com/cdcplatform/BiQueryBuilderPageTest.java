package com.cdcplatform;

import com.cdcplatform.model.Types.DatabaseType;
import com.cdcplatform.service.bi.BiQueryBuilder;
import com.cdcplatform.service.bi.BiQueryBuilder.CardConfig;
import com.cdcplatform.service.bi.BiQueryBuilder.Column;
import com.cdcplatform.service.bi.BiQueryBuilder.Dimension;
import com.cdcplatform.service.bi.BiQueryBuilder.Metric;
import com.cdcplatform.service.bi.BiQueryBuilder.Sort;
import com.cdcplatform.service.bi.BiQueryBuilder.Source;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分页 SQL 的拼装规则：翻页翻的是最终结果，不是源表。
 *
 * <p>这几条断言锁的是两个容易回归的点：
 * 一是没配排序时翻页必须有确定顺序，否则每页的行会重复或漏掉；
 * 二是计数要走同一份 SELECT 主体，有汇总时数的是分组数。
 */
class BiQueryBuilderPageTest {

    private final BiQueryBuilder builder = new BiQueryBuilder();

    private Source source() {
        return Source.table(DatabaseType.MYSQL, "shop", "orders", List.of(
                new Column("region", "region"),
                new Column("amount", "amount")));
    }

    private CardConfig detail() {
        return CardConfig.of(List.of(new Dimension("region")), List.of());
    }

    private CardConfig summary() {
        return new CardConfig(List.of(new Dimension("region")),
                List.of(new Metric("amount", "SUM", "销售额")), List.of(), null, 100);
    }

    @Test
    void addsLimitOffsetAndAStableOrderEvenWithoutConfiguredSort() {
        var plan = builder.buildPage(source(), detail(), 50, 100);

        assertThat(plan.sql()).contains("LIMIT 51 OFFSET 100");
        // 没配排序也要有 ORDER BY：不带的话数据库给的顺序不保证稳定
        assertThat(plan.sql()).contains("ORDER BY c0");
    }

    @Test
    void keepsTheConfiguredSortWhenPaging() {
        var plan = builder.buildPage(source(), new CardConfig(
                List.of(new Dimension("region")),
                List.of(new Metric("amount", "SUM", null)), List.of(),
                new Sort("metric", 0, "desc"), 100), 20, 40);

        // 主排序按卡片配置，后面补维度做 tie-breaker：
        // 只按 m0 排时大量分组的值相同，并列行的顺序不稳定，翻页会重复/漏行
        assertThat(plan.sql()).contains("ORDER BY m0 DESC, c0");
        assertThat(plan.sql()).contains("LIMIT 21 OFFSET 40");
    }

    @Test
    void ordersByEveryDimensionSoPagesNeverOverlap() {
        var plan = builder.buildPage(source(), CardConfig.of(
                List.of(new Dimension("region"), new Dimension("amount")), List.of()), 10, 30);

        assertThat(plan.sql()).contains("ORDER BY c0, c1");
    }

    @Test
    void countsGroupsInsteadOfRawRowsWhenAggregated() {
        var plan = builder.countResult(source(), summary());

        assertThat(plan.sql()).contains("SELECT COUNT(*) AS v FROM (SELECT 1 AS x FROM");
        assertThat(plan.sql()).contains("GROUP BY");
        // 计数不需要排序，也不该把排序参数带进来
        assertThat(plan.sql()).doesNotContain("ORDER BY");
        assertThat(plan.params()).isEmpty();
    }

    @Test
    void countsRowsWhenTheTableIsDetailed() {
        var plan = builder.countResult(source(), detail());

        assertThat(plan.sql()).contains("SELECT COUNT(*) AS v FROM (SELECT 1 AS x FROM");
        assertThat(plan.sql()).doesNotContain("GROUP BY");
    }

    @Test
    void capsThePageSizeSoACraftedRequestCannotPullEverything() {
        var plan = builder.buildPage(source(), detail(), 100000, 0);

        assertThat(plan.limit()).isEqualTo(BiQueryBuilder.MAX_PAGE_SIZE);
        assertThat(plan.sql()).contains("LIMIT " + (BiQueryBuilder.MAX_PAGE_SIZE + 1));
    }

    @Test
    void usesOffsetFetchOnSqlServer() {
        var plan = builder.buildPage(Source.table(DatabaseType.SQLSERVER, "shop", "orders",
                List.of(new Column("region", "region"))), detail(), 20, 60);

        assertThat(plan.sql()).contains("OFFSET 60 ROWS FETCH NEXT 21 ROWS ONLY");
        assertThat(plan.sql()).doesNotContain("LIMIT");
    }
}
