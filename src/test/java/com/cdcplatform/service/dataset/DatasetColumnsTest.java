package com.cdcplatform.service.dataset;

import com.cdcplatform.model.dataset.DatasetColumn;
import com.cdcplatform.service.dev.DevTempTableStore.ColumnMeta;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 直连数据集建集时的字段：展示名可改，原始字段名与类型必须来自数据源。
 */
class DatasetColumnsTest {

    private static List<ColumnMeta> metas() {
        return List.of(new ColumnMeta(1, "ORDER_ID", "BIGINT"),
                new ColumnMeta(2, "AMOUNT", "DECIMAL(38,10)"));
    }

    @Test
    void keepsTheSourceNamesWhenNothingWasRenamed() {
        List<DatasetColumn> columns = DatasetService.describeColumns(metas(), Map.of(), "该表没有可用字段");

        assertThat(columns).extracting(DatasetColumn::name).containsExactly("ORDER_ID", "AMOUNT");
        assertThat(columns).extracting(DatasetColumn::originalName).containsExactly("ORDER_ID", "AMOUNT");
        assertThat(columns).extracting(DatasetColumn::dataType).containsExactly("BIGINT", "DECIMAL(38,10)");
        assertThat(columns).extracting(DatasetColumn::ordinal).containsExactly(1, 2);
    }

    @Test
    void renamesOnlyTheDisplayName() {
        List<DatasetColumn> columns = DatasetService.describeColumns(metas(),
                Map.of("AMOUNT", "订单金额"), "该表没有可用字段");

        assertThat(columns.get(1).name()).isEqualTo("订单金额");
        // 原始字段名保持数据源里的那一列，改名不影响取数
        assertThat(columns.get(1).originalName()).isEqualTo("AMOUNT");
        assertThat(columns.get(1).dataType()).isEqualTo("DECIMAL(38,10)");
        assertThat(columns.get(0).name()).isEqualTo("ORDER_ID");
    }

    @Test
    void trimsNamesAndFallsBackWhenTheAliasIsBlank() {
        List<DatasetColumn> columns = DatasetService.describeColumns(metas(),
                Map.of("ORDER_ID", "  订单号  ", "AMOUNT", "  "), "该表没有可用字段");

        assertThat(columns).extracting(DatasetColumn::name).containsExactly("订单号", "AMOUNT");
    }

    @Test
    void rejectsDuplicateDisplayNames() {
        // 两列都叫「金额」时后端的卡片/筛选器会引用到错误的列上
        assertThatThrownBy(() -> DatasetService.describeColumns(metas(),
                Map.of("ORDER_ID", "金额", "AMOUNT", "金额"), "该表没有可用字段"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("字段名称不能重复");
    }

    @Test
    void rejectsEmptyColumnLists() {
        assertThatThrownBy(() -> DatasetService.describeColumns(List.of(), Map.of(), "SQL 没有返回任何字段"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SQL 没有返回任何字段");
    }
}
