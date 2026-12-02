package com.cdcplatform.service.bi;

import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.service.bi.BiQueryBuilder.CardConfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 卡片规则的唯一来源：编辑器保存、智能体提案、试算预览都走这里，避免三处判断漂移。
 *
 * <p>纯函数，不查库；数据集是否存在、列是否存在由调用方传入。
 */
public final class BiCardRules {
    public static final Set<String> TYPES = Set.of(
            "bar", "hbar", "stack", "line", "area", "combo", "scatter",
            "pie", "funnel", "table", "kpi", "text");
    public static final int MAX_TABLE_FIELDS = 50;
    public static final Set<String> AGGREGATIONS = Set.of(
            "SUM", "COUNT", "COUNT_DISTINCT", "AVG", "MIN", "MAX", "NONE");
    public static final Set<String> OPERATORS = Set.of(
            "=", "<>", "!=", ">", ">=", "<", "<=", "LIKE", "NOT LIKE",
            "IS NULL", "IS NOT NULL", "IN", "NOT IN", "BETWEEN");

    private BiCardRules() { }

    public static String normalizedType(BiCard card) {
        return card.type() == null ? "" : card.type().trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 校验单张卡。
     *
     * @param datasetColumns 数据集的展示列名；为 null 表示不检查列存在性
     * @return 错误文案列表，空表示通过
     */
    public static List<String> validate(BiCard card, Set<String> datasetColumns) {
        List<String> errors = new ArrayList<>();
        String type = normalizedType(card);
        String title = title(card);
        if (!TYPES.contains(type)) {
            errors.add("未知的卡片类型：" + card.type());
            return errors;
        }
        if (card.x() < 0 || card.y() < 0 || card.w() < 1 || card.w() > 12
                || card.h() < 1 || card.h() > 40) {
            errors.add("卡片「" + title + "」的布局超出范围");
        }
        if (card.x() + card.w() > 12) {
            errors.add("卡片「" + title + "」宽度超出 12 列网格");
        }
        if ("text".equals(type)) return errors;
        if (card.datasetId() == null) {
            errors.add("卡片「" + title + "」还没有选择数据集");
            return errors;
        }
        CardConfig config = CardConfig.parse(card.config());
        int dimensions = config.dimensions().size();
        int metrics = config.metrics().size();
        switch (type) {
            case "kpi" -> {
                if (metrics != 1) errors.add("指标卡「" + title + "」需要一个度量");
            }
            case "pie", "funnel" -> {
                if (dimensions != 1 || metrics != 1) errors.add("图「" + title + "」需要一个维度和一个度量");
            }
            case "bar", "hbar", "stack", "line", "area", "combo" -> {
                if (dimensions != 1 || metrics < 1 || metrics > 4) {
                    errors.add("图「" + title + "」需要一个维度和 1-4 个度量");
                }
            }
            case "scatter" -> {
                if (dimensions != 1 || metrics != 2) errors.add("散点图「" + title + "」需要一个维度和两个度量");
            }
            case "table" -> {
                if (dimensions + metrics == 0) errors.add("表格「" + title + "」至少要选一个字段");
                if (dimensions + metrics > MAX_TABLE_FIELDS) {
                    errors.add("表格「" + title + "」最多 " + MAX_TABLE_FIELDS + " 个字段");
                }
            }
            default -> { }
        }
        if (datasetColumns != null) {
            validateColumns(config, datasetColumns, title, errors);
        }
        return errors;
    }

    /** 引用的列必须存在；agg / op 必须在白名单内。 */
    private static void validateColumns(CardConfig config, Set<String> columns,
                                        String title, List<String> errors) {
        for (var dimension : config.dimensions()) {
            if (!columns.contains(dimension.column())) {
                errors.add("图「" + title + "」引用了不存在的字段：" + dimension.column());
            }
        }
        for (var metric : config.metrics()) {
            if (!columns.contains(metric.column())) {
                errors.add("图「" + title + "」引用了不存在的字段：" + metric.column());
            }
            if (metric.agg() != null && !AGGREGATIONS.contains(metric.agg().toUpperCase(Locale.ROOT))) {
                errors.add("图「" + title + "」不支持的聚合方式：" + metric.agg());
            }
        }
        for (var filter : config.filters()) {
            if (!columns.contains(filter.column())) {
                errors.add("图「" + title + "」筛选用到了不存在的字段：" + filter.column());
            }
            if (filter.op() != null && !OPERATORS.contains(filter.op().toUpperCase(Locale.ROOT))) {
                errors.add("图「" + title + "」不支持的筛选条件：" + filter.op());
            }
        }
    }

    public static String title(BiCard card) {
        return card.title() == null || card.title().isBlank() ? card.type() : card.title();
    }

    /**
     * 按卡片类型整理 config。
     *
     * <p>关键原则：<b>不截断行数</b>。图表按维度分组后，LIMIT 会把多出来的分组直接丢掉，
     * 导致「合计对不上、图上少几根柱子」——用户看到的就是数据错了。
     * 数据量靠筛选条件（filters）控制，再加服务端上限兜底，而不是靠 limit。
     *
     * <p>只有指标卡/文本卡强制 limit=1（它们本来就只出一行）。
     */
    public static Map<String, Object> normalizeConfig(String type, Map<String, Object> config) {
        Map<String, Object> out = config == null ? new LinkedHashMap<>() : new LinkedHashMap<>(config);
        String normalized = type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
        if ("kpi".equals(normalized) || "text".equals(normalized)) {
            out.put("limit", 1);
        } else {
            out.remove("limit");
        }
        return out;
    }
}
