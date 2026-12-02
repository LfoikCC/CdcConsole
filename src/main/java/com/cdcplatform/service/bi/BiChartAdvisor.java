package com.cdcplatform.service.bi;

import java.util.Locale;

/**
 * 字段类型 → 维度/度量角色、推荐聚合、推荐图型。
 *
 * <p>给智能体"生成看板"时提供决策依据，避免模型凭空猜。
 */
public final class BiChartAdvisor {
    private BiChartAdvisor() { }

    public static boolean numeric(String dataType) {
        if (dataType == null) return false;
        String type = dataType.toUpperCase(Locale.ROOT);
        return type.contains("INT") || type.contains("DECIMAL") || type.contains("NUMERIC")
                || type.contains("DOUBLE") || type.contains("REAL") || type.contains("FLOAT")
                || type.contains("NUMBER");
    }

    public static boolean timeLike(String dataType) {
        if (dataType == null) return false;
        String type = dataType.toUpperCase(Locale.ROOT);
        return type.contains("DATE") || type.contains("TIME");
    }

    public static String roleOf(String dataType) {
        return numeric(dataType) ? "metric" : "dimension";
    }

    /** 按列名与类型推荐聚合方式。 */
    public static String suggestedAgg(String columnName, String dataType) {
        String name = columnName == null ? "" : columnName.toLowerCase(Locale.ROOT);
        if (!numeric(dataType)) {
            if (name.contains("id") || name.contains("编号") || name.contains("单号")) return "COUNT_DISTINCT";
            return "COUNT";
        }
        if (name.contains("率") || name.contains("占比") || name.contains("avg") || name.contains("平均")) return "AVG";
        return "SUM";
    }

    /**
     * 推荐图型。
     *
     * @param timeDimension 维度是否时间型
     * @param shareIntent   语义上是否要表达"占比/构成"
     */
    public static String recommendType(int dimensions, int metrics,
                                       boolean timeDimension, boolean shareIntent) {
        if (dimensions == 0 && metrics == 1) return "kpi";
        if (dimensions == 1 && metrics == 1) {
            if (shareIntent) return "pie";
            return timeDimension ? "line" : "bar";
        }
        if (dimensions == 1 && metrics == 2) return timeDimension ? "combo" : "scatter";
        if (dimensions == 1 && metrics >= 3) return "stack";
        return "table";
    }
}
