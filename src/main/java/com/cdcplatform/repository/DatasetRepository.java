package com.cdcplatform.repository;

import com.cdcplatform.model.dataset.Dataset;
import com.cdcplatform.model.dataset.DatasetColumn;
import com.cdcplatform.model.dataset.DatasetFolder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Repository
public class DatasetRepository {

    private final JdbcClient jdbc;

    public DatasetRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 列表与统计共用的过滤条件：SQL 片段 + 具名参数。 */
    private record Filter(String where, Map<String, Object> params) {
    }

    private Filter filter(String q, String type, List<Long> folderIds, boolean rootOnly) {
        StringBuilder where = new StringBuilder();
        Map<String, Object> params = new LinkedHashMap<>();
        if (q != null && !q.isBlank()) {
            where.append(" AND LOWER(name) LIKE :like");
            params.put("like", "%" + q.trim().toLowerCase() + "%");
        }
        if (type != null && !type.isBlank()) {
            // 「数据库」这一栏包含选表和自定义 SQL 两种，前端传的是 DB
            if ("DB".equalsIgnoreCase(type.trim())) {
                where.append(" AND dataset_type IN ('TABLE', 'SQL')");
            } else {
                where.append(" AND dataset_type = :type");
                params.put("type", type.trim().toUpperCase(java.util.Locale.ROOT));
            }
        }
        if (rootOnly) {
            where.append(" AND folder_id IS NULL");
        } else if (folderIds != null && !folderIds.isEmpty()) {
            where.append(" AND folder_id IN (");
            for (int i = 0; i < folderIds.size(); i++) {
                if (i > 0) where.append(", ");
                where.append(":f").append(i);
                params.put("f" + i, folderIds.get(i));
            }
            where.append(")");
        }
        return new Filter(where.toString(), params);
    }

    private org.springframework.jdbc.core.simple.JdbcClient.StatementSpec bind(
            org.springframework.jdbc.core.simple.JdbcClient.StatementSpec spec, Map<String, Object> params) {
        for (var entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec;
    }

    /**
     * 数据集列表。
     *
     * @param folderIds 只看这些文件夹（调用方把子树 id 算进来）；null/空表示不按文件夹过滤
     * @param rootOnly  只看根目录（folder_id IS NULL）
     */
    public List<Dataset> datasets(String q, String type, List<Long> folderIds, boolean rootOnly) {
        Filter filter = filter(q, type, folderIds, rootOnly);
        var spec = bind(jdbc.sql("SELECT * FROM cdc_dataset WHERE 1=1" + filter.where()
                + " ORDER BY updated_at DESC, id DESC"), filter.params());
        return spec.query((rs, n) -> read(rs)).list();
    }

    /** 按类型统计（目录与关键字同列表口径，不受类型筛选影响）。 */
    public Map<String, Long> countByType(String q, List<Long> folderIds, boolean rootOnly) {
        Filter filter = filter(q, null, folderIds, rootOnly);
        var spec = bind(jdbc.sql("SELECT dataset_type, COUNT(*) AS total FROM cdc_dataset WHERE 1=1"
                + filter.where() + " GROUP BY dataset_type"), filter.params());
        Map<String, Long> counts = new LinkedHashMap<>();
        spec.query((rs, n) -> {
            counts.put(rs.getString("dataset_type"), rs.getLong("total"));
            return null;
        }).list();
        return counts;
    }

    public Dataset dataset(long id) {
        return jdbc.sql("SELECT * FROM cdc_dataset WHERE id=:id").param("id", id)
                .query((rs, n) -> read(rs)).optional()
                .orElseThrow(() -> new IllegalArgumentException("数据集 " + id + " 不存在"));
    }

    public List<DatasetColumn> columns(long id) {
        return jdbc.sql("SELECT * FROM cdc_dataset_column WHERE dataset_id=:id ORDER BY ordinal")
                .param("id", id)
                .query((rs, n) -> {
                    String name = rs.getString("name");
                    String original = rs.getString("original_name");
                    return new DatasetColumn(rs.getInt("ordinal"), name, rs.getString("data_type"),
                            rs.getBoolean("nullable"), original == null || original.isBlank() ? name : original);
                })
                .list();
    }

    public Map<String, Object> file(long id) {
        return jdbc.sql("SELECT * FROM cdc_dataset_file WHERE dataset_id=:id").param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("fileName", rs.getString("file_name"));
                    row.put("sizeBytes", rs.getLong("size_bytes"));
                    row.put("storagePath", rs.getString("storage_path"));
                    return row;
                }).optional().orElse(null);
    }

    public Map<String, Object> sheet(long id) {
        return jdbc.sql("SELECT * FROM cdc_dataset_sheet WHERE dataset_id=:id").param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("sheetIndex", rs.getInt("sheet_index"));
                    row.put("sheetName", rs.getString("sheet_name"));
                    row.put("headerRow", rs.getInt("header_row"));
                    row.put("dataStartRow", rs.getInt("data_start_row"));
                    row.put("rowCount", rs.getLong("row_count"));
                    row.put("storageTable", rs.getString("storage_table"));
                    row.put("dedupeKey", rs.getString("dedupe_key"));
                    return row;
                }).optional().orElse(null);
    }

    public long create(Dataset dataset, List<DatasetColumn> columns) {
        long id = dataset.id() == null ? nextId() : dataset.id();
        jdbc.sql("INSERT INTO cdc_dataset(id,name,description,dataset_type,account_id,database_name,table_name," +
                        "sql_text,storage_schema,storage_table,row_count,column_count,status,created_by,folder_id,created_at,updated_at) " +
                        "VALUES(:id,:name,:desc,:type,:account,:db,:table,:sql,:schema,:storage,:rows,:cols,:status,:by,:folder,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")
                .param("id", id).param("name", dataset.name()).param("desc", dataset.description())
                .param("type", dataset.datasetType()).param("account", dataset.accountId())
                .param("db", dataset.databaseName()).param("table", dataset.tableName())
                .param("sql", dataset.sqlText()).param("schema", dataset.storageSchema())
                .param("storage", dataset.storageTable()).param("rows", dataset.rowCount())
                .param("cols", dataset.columnCount()).param("status", dataset.status())
                .param("by", dataset.createdBy()).param("folder", dataset.folderId()).update();
        saveColumns(id, columns);
        return id;
    }

    /** 移动到文件夹；folderId 传 null 表示移回根目录。 */
    public void moveToFolder(long id, Long folderId) {
        jdbc.sql("UPDATE cdc_dataset SET folder_id = :folder, updated_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("id", id).param("folder", folderId).update();
    }

    // ------------------------------------------------------------- folders

    public List<DatasetFolder> folders() {
        return jdbc.sql("SELECT * FROM cdc_dataset_folder ORDER BY name, id")
                .query((rs, n) -> new DatasetFolder(rs.getLong("id"), rs.getString("name"),
                        (Long) rs.getObject("parent_id")))
                .list();
    }

    public DatasetFolder folder(long id) {
        return jdbc.sql("SELECT * FROM cdc_dataset_folder WHERE id = :id").param("id", id)
                .query((rs, n) -> new DatasetFolder(rs.getLong("id"), rs.getString("name"),
                        (Long) rs.getObject("parent_id")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("文件夹 " + id + " 不存在"));
    }

    public long createFolder(String name, Long parentId) {
        long id = nextId();
        jdbc.sql("INSERT INTO cdc_dataset_folder (id, name, parent_id) VALUES (:id, :name, :parentId)")
                .param("id", id).param("name", name).param("parentId", parentId).update();
        return id;
    }

    public void renameFolder(long id, String name) {
        jdbc.sql("UPDATE cdc_dataset_folder SET name = :name, updated_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("id", id).param("name", name).update();
    }

    /**
     * 删除文件夹：子文件夹与其中的数据集一并上移到父级，不删数据。
     *
     * <p>先读出 parentId 再改子级，否则 SQL 里自引用会读到已被改写的行。
     */
    public void deleteFolder(long id) {
        Long parentId = folder(id).parentId();
        jdbc.sql("UPDATE cdc_dataset_folder SET parent_id = :parentId WHERE parent_id = :id")
                .param("parentId", parentId).param("id", id).update();
        jdbc.sql("UPDATE cdc_dataset SET folder_id = :parentId WHERE folder_id = :id")
                .param("parentId", parentId).param("id", id).update();
        jdbc.sql("DELETE FROM cdc_dataset_folder WHERE id = :id").param("id", id).update();
    }

    public void saveColumns(long datasetId, List<DatasetColumn> columns) {
        jdbc.sql("DELETE FROM cdc_dataset_column WHERE dataset_id=:id").param("id", datasetId).update();
        for (DatasetColumn column : columns) {
            jdbc.sql("INSERT INTO cdc_dataset_column(dataset_id,ordinal,name,data_type,nullable,original_name) " +
                            "VALUES(:id,:ordinal,:name,:type,:nullable,:original)")
                    .param("id", datasetId).param("ordinal", column.ordinal()).param("name", column.name())
                    .param("type", column.dataType()).param("nullable", column.nullable())
                    .param("original", column.originalName()).update();
        }
        jdbc.sql("UPDATE cdc_dataset SET column_count=:count, updated_at=CURRENT_TIMESTAMP WHERE id=:id")
                .param("count", columns.size()).param("id", datasetId).update();
    }

    /** 只改展示名；{@code original_name} 留着给数据源与追加匹配用。 */
    public void updateColumnName(long datasetId, int ordinal, String name) {
        jdbc.sql("UPDATE cdc_dataset_column SET name=:name WHERE dataset_id=:id AND ordinal=:ordinal")
                .param("name", name).param("id", datasetId).param("ordinal", ordinal).update();
        jdbc.sql("UPDATE cdc_dataset SET updated_at=CURRENT_TIMESTAMP WHERE id=:id")
                .param("id", datasetId).update();
    }

    public void updateMeta(long id, String name, String description) {
        jdbc.sql("UPDATE cdc_dataset SET name=:name, description=:desc, updated_at=CURRENT_TIMESTAMP WHERE id=:id")
                .param("id", id).param("name", name).param("desc", description).update();
    }

    /** 只改数据源指向，不动 Excel 的物化表。 */
    public void updateSource(long id, String tableName, String sqlText) {
        jdbc.sql("UPDATE cdc_dataset SET table_name=:table, sql_text=:sql, updated_at=CURRENT_TIMESTAMP WHERE id=:id")
                .param("id", id).param("table", tableName).param("sql", sqlText).update();
    }

    /** 引用该数据集的数据流，用于改源前的提示。 */
    public List<Map<String, Object>> referencingFlows(long id) {
        return jdbc.sql("SELECT id, name FROM dev_flow WHERE graph_json LIKE :needle ORDER BY id")
                .param("needle", "%\"datasetId\":" + id + "%").query().listOfRows();
    }

    public void updateRowCount(long id, long rows) {
        jdbc.sql("UPDATE cdc_dataset SET row_count=:rows, status='READY', updated_at=CURRENT_TIMESTAMP WHERE id=:id")
                .param("id", id).param("rows", rows).update();
    }

    public void saveFile(long datasetId, String fileName, long size, String sha256, String path) {
        jdbc.sql("DELETE FROM cdc_dataset_file WHERE dataset_id=:id").param("id", datasetId).update();
        jdbc.sql("INSERT INTO cdc_dataset_file(dataset_id,file_name,size_bytes,sha256,storage_path) " +
                        "VALUES(:id,:name,:size,:sha,:path)")
                .param("id", datasetId).param("name", fileName).param("size", size)
                .param("sha", sha256).param("path", path).update();
    }

    public void saveSheet(long datasetId, int sheetIndex, String sheetName, int headerRow, int dataStartRow,
                          long rowCount, String storageTable) {
        saveSheet(datasetId, sheetIndex, sheetName, headerRow, dataStartRow, rowCount, storageTable, null);
    }

    public void saveSheet(long datasetId, int sheetIndex, String sheetName, int headerRow, int dataStartRow,
                          long rowCount, String storageTable, String dedupeKey) {
        jdbc.sql("DELETE FROM cdc_dataset_sheet WHERE dataset_id=:id").param("id", datasetId).update();
        jdbc.sql("INSERT INTO cdc_dataset_sheet(dataset_id,sheet_index,sheet_name,header_row,data_start_row,row_count,storage_table,dedupe_key) " +
                        "VALUES(:id,:index,:name,:header,:start,:rows,:table,:dedupe)")
                .param("id", datasetId).param("index", sheetIndex).param("name", sheetName)
                .param("header", headerRow).param("start", dataStartRow).param("rows", rowCount)
                .param("table", storageTable).param("dedupe", dedupeKey).update();
    }

    public void delete(long id) {
        dataset(id);
        jdbc.sql("DELETE FROM cdc_dataset WHERE id=:id").param("id", id).update();
    }

    /** 数据流里引用该数据集时不允许删除。 */
    public boolean referencedByFlow(long id) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dev_flow WHERE graph_json LIKE :needle")
                .param("needle", "%\"datasetId\":" + id + "%").query(Long.class).single();
        return count > 0;
    }

    public long nextId() {
        return jdbc.sql("SELECT NEXT VALUE FOR cdc_config_id").query(Long.class).single();
    }

    private void saveColumnsIfAny(long datasetId, List<DatasetColumn> columns) {
        if (!columns.isEmpty()) {
            saveColumns(datasetId, columns);
        }
    }


    private Dataset read(ResultSet rs) throws SQLException {
        return new Dataset(rs.getLong("id"), rs.getString("name"), rs.getString("description"),
                rs.getString("dataset_type"), (Long) rs.getObject("account_id", Long.class),
                rs.getString("database_name"), rs.getString("table_name"), rs.getString("sql_text"),
                rs.getString("storage_schema"), rs.getString("storage_table"),
                rs.getLong("row_count"), rs.getInt("column_count"), rs.getString("status"),
                rs.getString("created_by"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                (Long) rs.getObject("folder_id", Long.class));
    }
}
