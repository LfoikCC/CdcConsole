package com.cdcplatform.service.bi;

import com.cdcplatform.config.BiProperties;
import com.cdcplatform.model.Account;
import com.cdcplatform.model.SourceConfig;
import com.cdcplatform.model.Types.Capability;
import com.cdcplatform.model.dataset.Dataset;
import com.cdcplatform.repository.ConfigRepository;
import com.cdcplatform.repository.DatasetRepository;
import com.cdcplatform.service.ConnectionProbeService;
import com.cdcplatform.service.account.AccountAdapter;
import com.cdcplatform.service.account.AccountCapabilities;
import com.cdcplatform.service.bi.BiQueryBuilder.CardConfig;
import com.cdcplatform.service.bi.BiQueryBuilder.Column;
import com.cdcplatform.service.dev.DevTempTableStore;
import com.cdcplatform.service.sql.SqlIdentifiers;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 执行图表聚合查询。
 *
 * <p>三种数据集走两条路径：直连数据集（TABLE / SQL）开一条只读的源库连接，
 * 离线数据集（EXCEL / EXTRACT）查应用自己的 H2 物化表。两边都限制超时与行数。
 *
 * <p>结果**按列序号读取**：H2 会把标识符折成大写、MySQL 保持原样，按名字取会踩大小写不一致；
 * 展示用列名由 {@code Plan.labels()} 另外给出。
 */
@Service
public class BiQueryService {

    /**
     * 取数结果。
     *
     * <p>{@code total} / {@code offset} / {@code hasMore} 只对分页取数有意义；
     * 一次取完时给 -1 / 0 / false，前端据此决定分页条画不画。
     */
    public record Result(List<String> columns, List<List<Object>> rows, boolean truncated, long elapsedMs,
                         long total, long offset, boolean hasMore) {

        static Result plain(List<String> columns, List<List<Object>> rows, boolean truncated, long elapsedMs) {
            return new Result(columns, rows, truncated, elapsedMs, -1, 0, false);
        }
    }

    /** 一列的候选值：筛选的可选项、自定义排序的排序项都来自这里。 */
    public record ValueList(List<String> values, boolean truncated) {
    }

    private final BiQueryBuilder builder;
    private final DatasetRepository datasets;
    private final ConfigRepository configs;
    private final AccountAdapter adapter;
    private final ConnectionProbeService probe;
    private final DevTempTableStore datasetStore;
    private final DataSource dataSource;
    private final BiProperties props;

    public BiQueryService(BiQueryBuilder builder, DatasetRepository datasets, ConfigRepository configs,
                          AccountAdapter adapter, ConnectionProbeService probe,
                          @Qualifier("datasetTableStore") DevTempTableStore datasetStore,
                          DataSource dataSource, BiProperties props) {
        this.builder = builder;
        this.datasets = datasets;
        this.configs = configs;
        this.adapter = adapter;
        this.probe = probe;
        this.datasetStore = datasetStore;
        this.dataSource = dataSource;
        this.props = props;
    }

    /** 按数据集 + 图表配置取一次数。 */
    public Result query(long datasetId, CardConfig config) {
        long started = System.currentTimeMillis();
        Dataset dataset = datasets.dataset(datasetId);
        // 卡片自带的计算字段挂到数据源上，维度和数值按名字引用它们
        BiQueryBuilder.Source source = builder.withComputed(source(dataset),
                config == null ? null : config.computed());
        var plan = builder.build(source, config, props.getMaxRows());
        try (Connection connection = open(source, dataset)) {
            // 只读要在建 statement 之前设置：有些驱动一旦开始执行就不再接受
            connection.setReadOnly(!source.isStorage());
            try (PreparedStatement statement = connection.prepareStatement(plan.sql())) {
                statement.setQueryTimeout(props.getQueryTimeoutSeconds());
                statement.setFetchSize(200);
                statement.setMaxRows(plan.limit() + 1);
                for (int i = 0; i < plan.params().size(); i++) {
                    statement.setObject(i + 1, plan.params().get(i));
                }
                try (ResultSet rs = statement.executeQuery()) {
                    int width = plan.labels().size();
                    List<List<Object>> rows = new ArrayList<>();
                    boolean truncated = false;
                    while (rs.next()) {
                        if (rows.size() >= plan.limit()) {
                            truncated = true;
                            break;
                        }
                        rows.add(readRow(rs, width));
                    }
                    return Result.plain(plan.labels(), rows, truncated, System.currentTimeMillis() - started);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询失败：" + e.getMessage(), e);
        }
    }

    /**
     * 分页取一页：数据表卡片翻页用。
     *
     * <p>行和总数在**同一条连接**上算。总数查不出来时（大表上 {@code COUNT(*)} 超时是常事）
     * 只把 total 置成 -1，行照样返回——分页条会退化成「上一页 / 下一页」，
     * 而不是整张表打不开。
     */
    public Result queryPage(long datasetId, CardConfig config, long offset, int pageSize) {
        long started = System.currentTimeMillis();
        Dataset dataset = datasets.dataset(datasetId);
        BiQueryBuilder.Source source = builder.withComputed(source(dataset),
                config == null ? null : config.computed());
        var plan = builder.buildPage(source, config, pageSize, offset);
        try (Connection connection = open(source, dataset)) {
            // 只读要在建 statement 之前设置：有些驱动一旦开始执行就不再接受
            connection.setReadOnly(!source.isStorage());
            long total = total(connection, source, config);
            try (PreparedStatement statement = connection.prepareStatement(plan.sql())) {
                statement.setQueryTimeout(props.getQueryTimeoutSeconds());
                statement.setFetchSize(200);
                statement.setMaxRows(plan.limit() + 1);
                bind(statement, plan.params());
                try (ResultSet rs = statement.executeQuery()) {
                    int width = plan.labels().size();
                    List<List<Object>> rows = new ArrayList<>();
                    boolean hasMore = false;
                    while (rs.next()) {
                        if (rows.size() >= plan.limit()) {
                            hasMore = true;
                            break;
                        }
                        rows.add(readRow(rs, width));
                    }
                    return new Result(plan.labels(), rows, false, System.currentTimeMillis() - started,
                            total, Math.max(0, offset), hasMore);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("查询失败：" + e.getMessage(), e);
        }
    }

    /** 结果总行数：与取数同一条 SQL 主体，有汇总时数的是分组数。算不出来就返回 -1。 */
    private long total(Connection connection, BiQueryBuilder.Source source, CardConfig config) {
        // 没有维度的汇总结果只有一行，不用再查一次库
        if (config != null && config.dimensions().isEmpty() && !config.metrics().isEmpty()) {
            return 1;
        }
        try {
            var plan = builder.countResult(source, config);
            try (PreparedStatement statement = connection.prepareStatement(plan.sql())) {
                statement.setQueryTimeout(props.getQueryTimeoutSeconds());
                bind(statement, plan.params());
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0;
                }
            }
        } catch (SQLException | RuntimeException e) {
            return -1;
        }
    }

    private static List<Object> readRow(ResultSet rs, int width) throws SQLException {
        List<Object> row = new ArrayList<>(width);
        for (int i = 1; i <= width; i++) {
            row.add(rs.getObject(i));
        }
        return row;
    }

    private static void bind(PreparedStatement statement, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            statement.setObject(i + 1, params.get(i));
        }
    }

    /** 数据集总行数。库表类数据集的元数据里没有行数，只能现算。 */
    public long count(long datasetId) {
        Dataset dataset = datasets.dataset(datasetId);
        BiQueryBuilder.Source source = source(dataset);
        var plan = builder.countRows(source);
        try (Connection connection = open(source, dataset)) {
            connection.setReadOnly(!source.isStorage());
            try (PreparedStatement statement = connection.prepareStatement(plan.sql())) {
                statement.setQueryTimeout(props.getQueryTimeoutSeconds());
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("统计行数失败：" + e.getMessage(), e);
        }
    }

    /** 取某一列出现过的不重复值，最多 limit 个。 */
    public ValueList values(long datasetId, String column, int limit) {
        Dataset dataset = datasets.dataset(datasetId);
        BiQueryBuilder.Source source = source(dataset);
        var plan = builder.distinctValues(source, column, limit);
        try (Connection connection = open(source, dataset)) {
            connection.setReadOnly(!source.isStorage());
            try (PreparedStatement statement = connection.prepareStatement(plan.sql())) {
                statement.setQueryTimeout(props.getQueryTimeoutSeconds());
                statement.setFetchSize(200);
                statement.setMaxRows(plan.limit() + 1);
                try (ResultSet rs = statement.executeQuery()) {
                    List<String> values = new ArrayList<>();
                    boolean truncated = false;
                    while (rs.next()) {
                        if (values.size() >= plan.limit()) {
                            truncated = true;
                            break;
                        }
                        Object raw = rs.getObject(1);
                        if (raw != null) {
                            values.add(String.valueOf(raw));
                        }
                    }
                    return new ValueList(values, truncated);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取字段取值失败：" + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------- internals

    private Connection open(BiQueryBuilder.Source source, Dataset dataset) throws SQLException {
        if (source.isStorage()) {
            return dataSource.getConnection();
        }
        SourceConfig config = sourceConfig(dataset.accountId());
        String url = SqlIdentifiers.withTimeouts(
                probe.streamingUrl(config, source.database()), config.dbType(),
                props.getConnectTimeoutSeconds() * 1000, props.getQueryTimeoutSeconds() * 1000);
        return DriverManager.getConnection(url, config.username(), config.password());
    }

    private BiQueryBuilder.Source source(Dataset dataset) {
        if ("EXCEL".equals(dataset.datasetType()) || "EXTRACT".equals(dataset.datasetType())) {
            if (dataset.storageTable() == null || dataset.storageTable().isBlank()) {
                throw new IllegalArgumentException("数据集「" + dataset.name() + "」还没有物化数据，请先运行写入它的数据流");
            }
            String full = dataset.storageTable();
            int dot = full.indexOf('.');
            String schema = dot > 0 ? full.substring(0, dot) : "DATASET_STORE";
            String table = dot > 0 ? full.substring(dot + 1) : full;
            List<Column> columns = new ArrayList<>();
            try {
                for (var meta : datasetStore.columnsOf(full)) {
                    // 物理列是 C1..Cn，真实列名只用于展示
                    columns.add(new Column(meta.label(), meta.physical()));
                }
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("数据集「" + dataset.name() + "」还没有物化数据，请先运行写入它的数据流");
            }
            if (columns.isEmpty()) {
                throw new IllegalArgumentException("数据集「" + dataset.name() + "」还没有物化数据，请先运行写入它的数据流");
            }
            return BiQueryBuilder.Source.storage(schema, table, columns);
        }

        SourceConfig config = sourceConfig(dataset.accountId());
        String database = dataset.databaseName() == null || dataset.databaseName().isBlank()
                ? config.databaseName()
                : dataset.databaseName();
        List<Column> columns = new ArrayList<>();
        for (var column : datasets.columns(dataset.id())) {
            // name 是展示名，可被用户改；拼 SQL 必须用原始字段名
            String physical = column.originalName() == null || column.originalName().isBlank()
                    ? column.name()
                    : column.originalName();
            columns.add(new Column(column.name(), physical));
        }
        return "SQL".equals(dataset.datasetType())
                ? BiQueryBuilder.Source.sql(config.dbType(), database, dataset.sqlText(), columns)
                : BiQueryBuilder.Source.table(config.dbType(), database, dataset.tableName(), columns);
    }

    /** 数据集必须能查询；Kafka 这类没有查询能力的账户直接拒绝。 */
    private SourceConfig sourceConfig(long accountId) {
        Account account = configs.account(accountId, true);
        AccountCapabilities.require(account.accountType(), Capability.QUERY, "创建图表");
        return adapter.toSource(account);
    }
}
