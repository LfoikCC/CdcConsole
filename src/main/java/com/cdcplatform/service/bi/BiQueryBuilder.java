package com.cdcplatform.service.bi;

import com.cdcplatform.model.Types.DatabaseType;
import com.cdcplatform.service.dev.DevOperatorSql;
import com.cdcplatform.service.sql.SqlIdentifiers;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把「图表配置」翻译成一条聚合 SQL。
 *
 * <p>纯函数、不碰数据库：单元测试可以直接断言 SQL 与参数，不需要起 Spring。
 * 四种数据集在这里被抹平成一个 {@link Source}：
 * <ul>
 *   <li>TABLE → {@code `db`.`tbl`}，列就是真实列名；</li>
 *   <li>SQL   → {@code ( 用户 SQL ) src}，先过只读检查；</li>
 *   <li>EXCEL / EXTRACT → H2 里的物化表，**物理列名是 C1..Cn**，
 *       真实列名只在展示时用（这是本模块最容易踩的坑）。</li>
 * </ul>
 */
@Service
public class BiQueryBuilder {

    /**
     * 一个可查询的列：{@code label} 给用户看，{@code physical} 拼进 SQL。
     *
     * <p>{@code computed} 为真时 {@code physical} 是一段已经翻译好的表达式（不是列名），
     * 拼 SQL 时原样加括号，不能再当标识符去引用。
     */
    public record Column(String label, String physical, boolean computed) {

        public Column(String label, String physical) {
            this(label, physical, false);
        }
    }

    /** kind = TABLE | SQL | STORAGE；STORAGE 时 dialect 为 null（走 H2 双引号）。 */
    public record Source(String kind, DatabaseType dialect, String database, String table, String sql,
                         List<Column> columns) {

        public static Source table(DatabaseType dialect, String database, String table, List<Column> columns) {
            return new Source("TABLE", dialect, database, table, null, List.copyOf(columns));
        }

        public static Source sql(DatabaseType dialect, String database, String sql, List<Column> columns) {
            return new Source("SQL", dialect, database, null, sql, List.copyOf(columns));
        }

        public static Source storage(String schema, String table, List<Column> columns) {
            return new Source("STORAGE", null, schema, table, null, List.copyOf(columns));
        }

        boolean isStorage() {
            return "STORAGE".equals(kind);
        }
    }

    /** alias 为空时展示原始列名；用户改过别名就只显示别名（表头、图例会用到）。 */
    public record Dimension(String column, String alias) {

        public Dimension(String column) {
            this(column, null);
        }
    }

    public record Metric(String column, String agg, String alias) {
    }

    /**
     * 卡片上自定义的计算字段。
     *
     * <p>表达式里用 {@code {字段名}} 引用数据集字段，保存时不用关心底层物理列名
     * （Excel / 离线数据集的物理列是 C1..Cn）。{@code type} 取 NUMBER / TEXT / DATE，
     * 只影响它出现在「维度」还是「数值」里。
     */
    public record Computed(String name, String type, String expr) {

        public boolean numeric() {
            return "NUMBER".equalsIgnoreCase(type == null ? "" : type.trim());
        }
    }

    public record Filter(String column, String op, Object value) {
    }

    /** custom 是维度值的自定义顺序；为空表示按值本身升/降序。 */
    public record Sort(String by, int index, String dir, List<String> custom) {

        public Sort(String by, int index, String dir) {
            this(by, index, dir, List.of());
        }
    }

    public record CardConfig(List<Dimension> dimensions, List<Metric> metrics, List<Filter> filters,
                             Sort sort, Integer limit, List<Computed> computed) {

        public static CardConfig of(List<Dimension> dimensions, List<Metric> metrics) {
            return new CardConfig(dimensions, metrics, List.of(), null, null, List.of());
        }

        /** 没有计算字段时的老写法，省得每个调用点都补一个空列表。 */
        public CardConfig(List<Dimension> dimensions, List<Metric> metrics, List<Filter> filters,
                          Sort sort, Integer limit) {
            this(dimensions, metrics, filters, sort, limit, List.of());
        }

        /** 从卡片 JSON 解析。缺字段一律当空，不抛异常——半成品配置也要能预览。 */
        public static CardConfig parse(Map<String, Object> raw) {
            Map<String, Object> config = raw == null ? Map.of() : raw;
            List<Dimension> dimensions = new ArrayList<>();
            for (Map<String, Object> item : maps(config.get("dimensions"))) {
                String column = text(item.get("column"));
                if (column != null) {
                    dimensions.add(new Dimension(column, text(item.get("alias"))));
                }
            }
            List<Metric> metrics = new ArrayList<>();
            for (Map<String, Object> item : maps(config.get("metrics"))) {
                String column = text(item.get("column"));
                String agg = text(item.get("agg"));
                if (agg != null) {
                    metrics.add(new Metric(column == null ? "" : column, agg, text(item.get("alias"))));
                }
            }
            List<Filter> filters = new ArrayList<>();
            for (Map<String, Object> item : maps(config.get("filters"))) {
                String column = text(item.get("column"));
                String op = text(item.get("op"));
                if (column != null && op != null) {
                    filters.add(new Filter(column, op, item.get("value")));
                }
            }
            Sort sort = null;
            if (config.get("sort") instanceof Map<?, ?> rawSort) {
                String by = text(rawSort.get("by"));
                String dir = text(rawSort.get("dir"));
                if (by != null && !"none".equalsIgnoreCase(by)) {
                    List<String> custom = new ArrayList<>();
                    if (rawSort.get("custom") instanceof List<?> items) {
                        for (Object item : items) {
                            if (item != null) {
                                custom.add(String.valueOf(item));
                            }
                        }
                    }
                    sort = new Sort(by, number(rawSort.get("index")), dir == null ? "desc" : dir, custom);
                }
            }
            List<Computed> computed = new ArrayList<>();
            for (Map<String, Object> item : maps(config.get("computed"))) {
                String name = text(item.get("name"));
                String expr = text(item.get("expr"));
                if (name != null && expr != null) {
                    computed.add(new Computed(name.trim(), text(item.get("type")), expr));
                }
            }
            // 没写 limit 就是"不限制"，必须留成 null：
            // number() 对缺失值返回 0，直接传进去会让查询变成 LIMIT 1，整张图只剩一行
            Object rawLimit = config.get("limit");
            Integer limit = null;
            if (rawLimit != null) {
                int parsedLimit = number(rawLimit);
                limit = parsedLimit > 0 ? parsedLimit : null;
            }
            return new CardConfig(dimensions, metrics, filters, sort, limit, computed);
        }
    }

    /** 生成结果：{@code labels} 是展示用列名，顺序与 SELECT 一致。 */
    public record Plan(String sql, List<Object> params, List<String> labels, int limit) {
    }

    /** 表达式里的字段引用：{@code {字段名}}，保存时不用关心 Excel 数据集的 C1..Cn 物理列名。 */
    private static final Pattern COMPUTED_REF = Pattern.compile("\\{([^{}]+)}");
    /** 表达式里已经带聚合函数时，外面不能再包一层 SUM/AVG，否则 SQL 直接报嵌套聚合。 */
    private static final Pattern AGGREGATE_CALL =
            Pattern.compile("\\b(SUM|COUNT|AVG|MIN|MAX)\\s*\\(", Pattern.CASE_INSENSITIVE);

    /**
     * 把卡片上的计算字段翻译成「表达式列」挂到数据源上。
     *
     * <p>{@code {字段}} 换成该字段的物理列引用（库表走方言引号，Excel / 离线走 H2 双引号），
     * 之后维度和数值按名字引用它就跟普通字段一样。
     */
    public Source withComputed(Source source, List<Computed> computed) {
        if (source == null || computed == null || computed.isEmpty()) {
            return source;
        }
        List<Column> columns = new ArrayList<>(source.columns());
        for (Computed item : computed) {
            String name = item.name() == null ? "" : item.name().trim();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("计算字段名称不能为空");
            }
            boolean clash = source.columns().stream()
                    .anyMatch(column -> column.label().equals(name) || column.physical().equals(name));
            if (clash) {
                throw new IllegalArgumentException("计算字段「" + name + "」与数据集已有字段重名");
            }
            columns.add(new Column(name, translate(source, item), true));
        }
        return new Source(source.kind(), source.dialect(), source.database(), source.table(),
                source.sql(), List.copyOf(columns));
    }

    private String translate(Source source, Computed item) {
        String expr = item.expr() == null ? "" : item.expr().trim();
        String name = item.name() == null ? "" : item.name().trim();
        if (expr.isEmpty()) {
            throw new IllegalArgumentException("计算字段「" + name + "」的表达式为空");
        }
        if (expr.contains(";") || expr.contains("--") || expr.contains("/*")) {
            throw new IllegalArgumentException("计算字段「" + name + "」只能写一个表达式，不能带分号或注释");
        }
        Matcher matcher = COMPUTED_REF.matcher(expr);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String reference = matcher.group(1).trim();
            Column column = source.columns().stream()
                    .filter(item2 -> item2.label().equals(reference) || item2.physical().equals(reference))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "计算字段「" + name + "」引用了不存在的字段：" + reference));
            matcher.appendReplacement(out, Matcher.quoteReplacement(expr(source, column)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static final Set<String> OPS = Set.of("=", "<>", "!=", ">", ">=", "<", "<=",
            "LIKE", "NOT LIKE", "IS NULL", "IS NOT NULL", "IN", "NOT IN", "BETWEEN");

    /** 不聚合：维度拖进数值、或用户显式选「无处理」时用。 */
    public static final String NO_AGG = "NONE";
    // 候选值接口一次最多给 200 个，全选也不能被卡住，所以放到 500
    private static final int MAX_IN_VALUES = 500;
    /** 一页最多多少行：分页条最大给到 200，这里留点余量，同时防止有人手改请求体拖垮库。 */
    public static final int MAX_PAGE_SIZE = 500;

    /**
     * 一次取完（图表、指标卡用）。
     *
     * <p>{@code maxRows} 是服务端的兜底上限，和卡片自己的 {@code limit} 取小。
     */
    public Plan build(Source source, CardConfig config, int maxRows) {
        CardConfig safe = config == null ? CardConfig.of(List.of(), List.of()) : config;
        Select core = select(source, safe);
        List<Object> params = new ArrayList<>(core.whereParams());
        StringBuilder sql = head(core);

        String orderBy = orderByClause(safe, source, params);
        if (orderBy != null) {
            sql.append(" ORDER BY ").append(orderBy);
        } else if (isSqlServer(source)) {
            // OFFSET/FETCH 强制要求 ORDER BY，没配排序时补一个稳定的默认排序
            sql.append(" ORDER BY ").append(safe.dimensions().isEmpty() ? "m0" : "c0");
        }

        // 没配 limit 就是不截断，只受服务端上限约束：
        // 分组结果被 LIMIT 砍掉会让图表少几组、合计对不上，属于数据错误而不只是显示问题
        int limit = Math.max(1, Math.min(safe.limit() == null ? maxRows : safe.limit(), Math.max(1, maxRows)));
        // 多取一行：执行层靠「还有没有下一行」判断结果是否被截断，SQL 侧直接写 n 就永远判不出来
        int fetch = limit + 1;
        sql.append(isSqlServer(source)
                ? " OFFSET 0 ROWS FETCH NEXT " + fetch + " ROWS ONLY"
                : " LIMIT " + fetch);

        return new Plan(sql.toString(), params, core.labels(), limit);
    }

    /**
     * 分页取一页：数据表卡片翻页用。
     *
     * <p>分页发生在**最终结果**上，不在源表上：有维度和汇总时 {@code LIMIT/OFFSET} 作用在
     * {@code GROUP BY} 之后，所以翻页翻的是分组结果，不会退化成明细行、也不会把一组的数拆开。
     */
    public Plan buildPage(Source source, CardConfig config, int pageSize, long offset) {
        CardConfig safe = config == null ? CardConfig.of(List.of(), List.of()) : config;
        Select core = select(source, safe);
        int size = Math.max(1, Math.min(pageSize, MAX_PAGE_SIZE));
        long from = Math.max(0, offset);
        List<Object> params = new ArrayList<>(core.whereParams());
        StringBuilder sql = head(core);

        String orderBy = orderByClause(safe, source, params);
        sql.append(" ORDER BY ").append(stableOrder(orderBy, safe));

        // 多取一行判断「还有没有下一页」：总数算不出来时，分页条要靠它决定下一页能不能点
        int fetch = size + 1;
        sql.append(isSqlServer(source)
                ? " OFFSET " + from + " ROWS FETCH NEXT " + fetch + " ROWS ONLY"
                : " LIMIT " + fetch + " OFFSET " + from);

        return new Plan(sql.toString(), params, core.labels(), size);
    }

    /**
     * 翻页用的排序：在卡片配置的排序后面补上确定性的 tie-breaker。
     *
     * <p>这是分页最容易踩的坑——只按「计数」「求和」排时，大量分组的值相同，
     * 数据库对并列行不保证顺序，{@code LIMIT/OFFSET} 会在第 2 页把第 1 页的行再给一遍、
     * 同时漏掉另一些行。表面上汇总数没变（并列行的值本来就一样），实际上有些分组
     * 一次都没出现，有些出现了两次。
     *
     * <p>把维度（没有维度就用汇总列）整组追加到排序末尾：维度组合在一行结果里是唯一的，
     * 加上去顺序就定死了。
     */
    private static String stableOrder(String primary, CardConfig config) {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < config.dimensions().size(); i++) {
            keys.add("c" + i);
        }
        for (int i = 0; i < config.metrics().size(); i++) {
            keys.add("m" + i);
        }
        StringBuilder order = new StringBuilder(primary == null ? "" : primary);
        for (String key : keys) {
            // 主排序已经是这一列就不重复写
            if (primary != null && primary.startsWith(key + " ")) {
                continue;
            }
            order.append(order.length() == 0 ? "" : ", ").append(key);
        }
        return order.toString();
    }

    /**
     * 同一份配置下的结果总行数：有汇总时是**分组数**，不是源表行数。
     *
     * <p>用子查询而不是 {@code COUNT(DISTINCT ...)}：维度可能有好几个，
     * 而且带 GROUP BY 的口径与取数那条 SQL 完全一致，不会出现「总数和翻页对不上」。
     */
    public Plan countResult(Source source, CardConfig config) {
        CardConfig safe = config == null ? CardConfig.of(List.of(), List.of()) : config;
        Select core = select(source, safe);
        // SELECT 1 + GROUP BY：临时结果里不带宽字段，比再拼一遍完整 SELECT 便宜
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) AS v FROM (SELECT 1 AS x FROM ")
                .append(core.from());
        if (core.where() != null) {
            sql.append(" WHERE ").append(core.where());
        }
        if (core.grouped()) {
            sql.append(" GROUP BY ").append(String.join(", ", core.groupBy()));
        }
        sql.append(") t");
        return new Plan(sql.toString(), new ArrayList<>(core.whereParams()), List.of("总行数"), 1);
    }

    /**
     * SELECT 主体：字段、分组、过滤、数据源。
     *
     * <p>取数、分页、计数三条路径都从这里出发，口径不可能跑偏——
     * 分开拼最容易出的事故就是「总数按明细算、翻页按分组算」。
     */
    private record Select(List<String> columns, List<String> labels, List<String> groupBy,
                          String where, List<Object> whereParams, String from, boolean grouped) {
    }

    private Select select(Source source, CardConfig safe) {
        if (source == null) {
            throw new IllegalArgumentException("卡片还没有选择数据集");
        }
        if (safe.dimensions().isEmpty() && safe.metrics().isEmpty()) {
            throw new IllegalArgumentException("卡片还没有选择字段");
        }

        List<String> columns = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> groupBy = new ArrayList<>();
        for (int i = 0; i < safe.dimensions().size(); i++) {
            Dimension dimension = safe.dimensions().get(i);
            Column column = requireColumn(source, dimension.column());
            requireGroupable(column);
            String alias = "c" + i;
            String expression = expr(source, column);
            columns.add(expression + " AS " + alias);
            // GROUP BY 必须重复表达式：SQL Server 不接受按别名分组
            groupBy.add(expression);
            labels.add(blank(dimension.alias()) ? column.label() : dimension.alias().trim());
        }
        for (int i = 0; i < safe.metrics().size(); i++) {
            String alias = "m" + i;
            Metric metric = safe.metrics().get(i);
            String function = metric.agg() == null ? "" : metric.agg().trim().toUpperCase(Locale.ROOT);
            String inner = metric.column() == null || metric.column().isBlank()
                    ? null
                    : expr(source, requireColumn(source, metric.column()));
            if (inner != null && !NO_AGG.equals(function)) {
                Column target = requireColumn(source, metric.column());
                requireAggregatable(target, function);
            }
            if (NO_AGG.equals(function)) {
                // 无处理：原样取这一列，不做聚合
                if (inner == null) {
                    throw new IllegalArgumentException("无处理需要选择一个字段");
                }
                columns.add(inner + " AS " + alias);
                // 有维度时它就是分组键，否则 SQL 直接报「列不在 GROUP BY 中」
                if (!safe.dimensions().isEmpty()) {
                    groupBy.add(inner);
                }
                labels.add(blank(metric.alias()) ? columnLabel(source, metric.column()) : metric.alias().trim());
                continue;
            }
            if (!DevOperatorSql.AGG_FUNCTIONS.contains(function)) {
                throw new IllegalArgumentException("不支持的聚合方式：" + metric.agg());
            }
            if (inner == null && !"COUNT".equals(function)) {
                throw new IllegalArgumentException(function + " 需要选择一个字段");
            }
            columns.add(aggregate(function, inner) + " AS " + alias);
            labels.add(blank(metric.alias()) ? labelOf(source, metric, function, inner == null) : metric.alias().trim());
        }

        List<Object> whereParams = new ArrayList<>();
        String where = whereClause(source, safe.filters(), whereParams);
        // 只有「既有维度又有汇总」才是聚合查询；只拖维度是明细表，只拖汇总是单行
        boolean grouped = !groupBy.isEmpty() && !safe.metrics().isEmpty();
        return new Select(columns, labels, groupBy, where, whereParams, fromClause(source), grouped);
    }

    private StringBuilder head(Select core) {
        StringBuilder sql = new StringBuilder("SELECT ").append(String.join(", ", core.columns()))
                .append(" FROM ").append(core.from());
        if (core.where() != null) {
            sql.append(" WHERE ").append(core.where());
        }
        if (core.grouped()) {
            sql.append(" GROUP BY ").append(String.join(", ", core.groupBy()));
        }
        return sql;
    }

    /** 数据集总行数：数据集元数据里对库表一直是 0，只能在编辑器里按需算一次。 */
    public Plan countRows(Source source) {
        if (source == null) {
            throw new IllegalArgumentException("卡片还没有选择数据集");
        }
        return new Plan("SELECT COUNT(*) AS v FROM " + fromClause(source), List.of(), List.of("行数"), 1);
    }

    /** 取某一列的取值清单（筛选的可选项、自定义排序的候选值都用它）。 */
    public Plan distinctValues(Source source, String column, int limit) {
        if (source == null) {
            throw new IllegalArgumentException("卡片还没有选择数据集");
        }
        Column col = requireColumn(source, column);
        String expression = expr(source, col);
        int capped = Math.max(1, Math.min(limit, 1000));
        int fetch = capped + 1;
        String sql = "SELECT DISTINCT " + expression + " AS v FROM " + fromClause(source)
                + " WHERE " + expression + " IS NOT NULL"
                + (isSqlServer(source)
                ? " ORDER BY v OFFSET 0 ROWS FETCH NEXT " + fetch + " ROWS ONLY"
                : " ORDER BY 1 LIMIT " + fetch);
        return new Plan(sql, List.of(), List.of(col.label()), capped);
    }

    // ------------------------------------------------------------- 片段拼装

    private String fromClause(Source source) {
        if (source.isStorage()) {
            return SqlIdentifiers.h2Quote(source.database()) + "." + SqlIdentifiers.h2Quote(source.table());
        }
        if ("SQL".equals(source.kind())) {
            String cleaned = SqlIdentifiers.stripComments(source.sql());
            if (!SqlIdentifiers.isReadOnlyQuery(cleaned)) {
                throw new IllegalArgumentException("数据集 SQL 只支持单条 SELECT 或 WITH 查询");
            }
            return "(" + SqlIdentifiers.quoteQualifiedNames(cleaned, source.dialect()) + ") src";
        }
        return SqlIdentifiers.qualified(source.dialect(), source.database(), source.table());
    }

    private String whereClause(Source source, List<Filter> filters, List<Object> params) {
        if (filters == null || filters.isEmpty()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (Filter filter : filters) {
            String op = filter.op() == null ? "" : filter.op().trim().toUpperCase(Locale.ROOT);
            if (!OPS.contains(op)) {
                throw new IllegalArgumentException("不支持的筛选操作符：" + filter.op());
            }
            String column = expr(source, requireColumn(source, filter.column()));
            switch (op) {
                case "IS NULL", "IS NOT NULL" -> parts.add(column + " " + op);
                case "IN", "NOT IN" -> {
                    List<Object> values = valuesOf(filter.value());
                    // 还没勾选任何值时不参与过滤，和空值的条件筛选保持一致
                    if (values.isEmpty()) {
                        continue;
                    }
                    if (values.size() > MAX_IN_VALUES) {
                        throw new IllegalArgumentException("筛选条件 " + op + " 最多 " + MAX_IN_VALUES + " 个值");
                    }
                    String list = column + " " + op + " ("
                            + String.join(", ", values.stream().map(v -> "?").toList()) + ")";
                    if ("NOT IN".equals(op)) {
                        // 排除时空值不能被顺手干掉：SQL 里 NULL NOT IN (...) 结果是 UNKNOWN，
                        // 整行会被过滤掉，用户看到的就是「勾了排除数据全没了」
                        parts.add("(" + list + " OR " + column + " IS NULL)");
                    } else {
                        parts.add(list);
                    }
                    params.addAll(values);
                }
                case "BETWEEN" -> {
                    List<Object> range = rangeValuesOf(filter.value());
                    Object from = range.isEmpty() ? null : range.get(0);
                    Object to = range.size() < 2 ? null : range.get(1);
                    if (from == null && to == null) {
                        continue;
                    }
                    if (from != null && to != null) {
                        parts.add(column + " BETWEEN ? AND ?");
                        params.add(from);
                        // 只给日期（2026-12-05）时右边界是当天 00:00:00，
                        // 时间戳列（2026-12-05 14:30）会被排除掉，「今天」永远查不到数据。
                        params.add(endOfDay(to));
                    } else if (from != null) {
                        parts.add(column + " >= ?");
                        params.add(from);
                    } else {
                        parts.add(column + " <= ?");
                        params.add(endOfDay(to));
                    }
                }
                default -> {
                    // 条件还没填完（刚拖进来、值还空着）就不参与过滤，
                    // 否则卡片会在拖入的瞬间变成空表，看起来像坏了
                    if (filter.value() == null || (filter.value() instanceof String text && text.isBlank())) {
                        continue;
                    }
                    parts.add(column + ("!=".equals(op) ? " <> " : " " + op + " ") + "?");
                    params.add(filter.value());
                }
            }
        }
        // 全部条件都没填完时不要拼出空的 WHERE
        return parts.isEmpty() ? null : String.join(" AND ", parts);
    }

    private String orderByClause(CardConfig config, Source source, List<Object> params) {
        Sort sort = config.sort();
        if (sort == null) {
            return null;
        }
        String alias;
        if ("metric".equalsIgnoreCase(sort.by())) {
            if (sort.index() < 0 || sort.index() >= config.metrics().size()) {
                throw new IllegalArgumentException("排序的度量序号越界：" + sort.index());
            }
            alias = "m" + sort.index();
        } else if ("dimension".equalsIgnoreCase(sort.by())) {
            if (sort.index() < 0 || sort.index() >= config.dimensions().size()) {
                throw new IllegalArgumentException("排序的维度序号越界：" + sort.index());
            }
            alias = "c" + sort.index();
        } else {
            return null;
        }
        String dir = "asc".equalsIgnoreCase(sort.dir()) ? "ASC" : "DESC";
        // 自定义排序：按用户给的取值顺序排，没列到的值排在最后
        if ("dimension".equalsIgnoreCase(sort.by()) && sort.custom() != null && !sort.custom().isEmpty()) {
            Dimension dimension = config.dimensions().get(sort.index());
            String expression = expr(source, requireColumn(source, dimension.column()));
            StringBuilder cases = new StringBuilder("CASE ").append(expression);
            for (int i = 0; i < sort.custom().size(); i++) {
                cases.append(" WHEN ? THEN ").append(i);
                params.add(sort.custom().get(i));
            }
            cases.append(" ELSE ").append(sort.custom().size()).append(" END");
            return cases + " " + dir;
        }
        return alias + " " + dir;
    }

    private static String aggregate(String function, String inner) {
        if (inner == null) {
            return function + "(*)";
        }
        return "COUNT_DISTINCT".equals(function) ? "COUNT(DISTINCT " + inner + ")" : function + "(" + inner + ")";
    }

    /** 汇总方式的展示名：图例、表头直接用这一份，和编辑器里的选项保持一致。 */
    private static final Map<String, String> AGG_LABELS = Map.of(
            "SUM", "求和", "COUNT", "计数", "COUNT_DISTINCT", "去重计数",
            "AVG", "平均值", "MIN", "最小值", "MAX", "最大值");

    private static String labelOf(Source source, Metric metric, String function, boolean countAll) {
        if (countAll) {
            return "行数";
        }
        return AGG_LABELS.getOrDefault(function, function) + "(" + columnLabel(source, metric.column()) + ")";
    }

    private static String columnLabel(Source source, String name) {
        return source.columns().stream()
                .filter(item -> item.label().equals(name) || item.physical().equals(name))
                .map(Column::label).findFirst().orElse(name);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String expr(Source source, Column column) {
        if (column.computed()) {
            // 计算字段的 physical 是表达式，不能再加引号，否则会被当成列名
            return "(" + column.physical() + ")";
        }
        return source.isStorage()
                ? SqlIdentifiers.h2Quote(column.physical())
                : SqlIdentifiers.quote(source.dialect(), column.physical());
    }

    private static Column requireColumn(Source source, String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("字段不能为空");
        }
        return source.columns().stream()
                .filter(item -> item.label().equals(name) || item.physical().equals(name))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("数据集里没有字段：" + name));
    }

    /** 含聚合函数的计算字段不能当分组键——GROUP BY SUM(x) 这种 SQL 没人能跑。 */
    private static void requireGroupable(Column column) {
        if (column.computed() && AGGREGATE_CALL.matcher(column.physical()).find()) {
            throw new IllegalArgumentException(
                    "计算字段「" + column.label() + "」含聚合函数，只能放进数值，不能当维度");
        }
    }

    /** 已经是聚合表达式的计算字段，外面不能再套一层聚合。 */
    private static void requireAggregatable(Column column, String function) {
        if (column.computed() && AGGREGATE_CALL.matcher(column.physical()).find()) {
            throw new IllegalArgumentException(
                    "计算字段「" + column.label() + "」已经带聚合函数，" + function + " 会变成嵌套聚合，汇总方式请选「无处理」");
        }
    }

    private static boolean isSqlServer(Source source) {
        return source.dialect() == DatabaseType.SQLSERVER;
    }

    // --------------------------------------------------------------- 小工具

    private static List<Map<String, Object>> maps(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> typed = (Map<String, Object>) map;
                    result.add(typed);
                }
            }
        }
        return result;
    }

    private static List<Object> valuesOf(Object raw) {
        Set<Object> values = new LinkedHashSet<>();
        if (raw instanceof List<?> list) {
            values.addAll(list);
        } else if (raw != null) {
            for (String part : String.valueOf(raw).split(",")) {
                if (!part.isBlank()) {
                    values.add(part.trim());
                }
            }
        }
        return new ArrayList<>(values);
    }

    /**
     * 区间用：保持原顺序、不做去重。
     *
     * <p>选「今天」时起止是同一个日期，用 {@link #valuesOf} 会被 LinkedHashSet 合并成
     * 一个值，区间就退化成「只给了下限」，右边界补不到当天结束。
     */
    private static List<Object> rangeValuesOf(Object raw) {
        List<Object> values = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                // 数字区间要保持原类型，别被转成字符串
                if (item == null) {
                    values.add(null);
                } else if (item instanceof String text) {
                    values.add(text.isBlank() ? null : text.trim());
                } else {
                    values.add(item);
                }
            }
        } else if (raw != null) {
            for (String part : String.valueOf(raw).split(",")) {
                values.add(part.isBlank() ? null : part.trim());
            }
        }
        return values;
    }

    /**
     * 日期筛选的右边界：只给到「日」时补到当天 23:59:59.999。
     *
     * <p>数据库里 updated_at 这类列是时间戳，`BETWEEN '2026-12-05' AND '2026-12-05'`
     * 实际等价于只匹配 00:00:00 那一瞬，选「今天」会一条数据都查不到。
     *
     * <p>右边界只要是纯日期就一律扩展，<b>不管起止是不是同一天</b>：以前只在同一天时补，
     * 于是「最近 7 天」（2026-11-29 ~ 2026-12-05）这类结束于今天的区间照样把今天整天
     * 排除在外——同一个筛选器叠一个「今天」就互相把结果抵消成空表。带时间的值原样保留。
     */
    static Object endOfDay(Object to) {
        if (!(to instanceof String end) || end.isBlank()) return to;
        String trimmed = end.trim();
        if (!DATE_ONLY.matcher(trimmed).matches()) return to;
        return trimmed + " 23:59:59.999";
    }

    /** 兼容旧调用名：语义已放宽为「右边界是纯日期就补到当天结束」。 */
    static Object endOfDayIfSameDate(Object from, Object to) {
        return endOfDay(to);
    }

    private static final java.util.regex.Pattern DATE_ONLY =
            java.util.regex.Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static int number(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return value == null ? 0 : Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
