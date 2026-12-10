package com.cdcplatform.repository;

import com.cdcplatform.model.bi.BiCard;
import com.cdcplatform.model.bi.BiDashboard;
import com.cdcplatform.model.bi.BiDashboardFolder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 数据看板的持久层。与 {@code DevFlowRepository} 同一套约定：
 * ID 取自 {@code cdc_config_id} 序列，JSON 列用 CLOB + Jackson，时间戳交给 SQL 侧。
 */
@Repository
public class BiDashboardRepository {

    /** 列表/详情都要带上卡片数，两处共用同一段 SELECT，避免字段漏改。 */
    private static final String SELECT_DASHBOARD = """
            SELECT d.*, (SELECT COUNT(*) FROM bi_dashboard_card c WHERE c.dashboard_id = d.id) AS card_count
              FROM bi_dashboard d""";

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public BiDashboardRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // ------------------------------------------------------------ dashboards

    /** 列表与统计共用的过滤条件：SQL 片段 + 具名参数。 */
    private record Filter(String where, Map<String, Object> params) {
    }

    /**
     * @param publishedOnly 非管理员只能看到已发布的看板，由调用方按角色决定
     * @param folderIds     只看这些文件夹（调用方负责把子树 id 算进来）；null/空表示不按文件夹过滤
     * @param rootOnly      只看根目录（folder_id IS NULL）
     */
    private Filter filter(String q, String status, boolean publishedOnly,
                          List<Long> folderIds, boolean rootOnly) {
        StringBuilder where = new StringBuilder();
        Map<String, Object> params = new LinkedHashMap<>();
        if (q != null && !q.isBlank()) {
            where.append(" AND LOWER(d.name) LIKE :like");
            params.put("like", "%" + q.trim().toLowerCase(Locale.ROOT) + "%");
        }
        if (status != null && !status.isBlank()) {
            where.append(" AND d.status = :status");
            params.put("status", status.trim().toUpperCase(Locale.ROOT));
        }
        if (publishedOnly) {
            where.append(" AND d.status = 'PUBLISHED'");
        }
        if (rootOnly) {
            where.append(" AND d.folder_id IS NULL");
        } else if (folderIds != null && !folderIds.isEmpty()) {
            // 显式占位符：JdbcClient 对集合参数的展开依赖版本，写死更稳
            where.append(" AND d.folder_id IN (");
            for (int i = 0; i < folderIds.size(); i++) {
                where.append(i > 0 ? ", :f" : ":f").append(i);
                params.put("f" + i, folderIds.get(i));
            }
            where.append(')');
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

    public List<BiDashboard> dashboards(String q, String status, boolean publishedOnly,
                                        List<Long> folderIds, boolean rootOnly) {
        Filter filter = filter(q, status, publishedOnly, folderIds, rootOnly);
        var spec = bind(jdbc.sql(SELECT_DASHBOARD + " WHERE 1=1" + filter.where()
                + " ORDER BY d.updated_at DESC, d.id DESC"), filter.params());
        return spec.query((rs, n) -> readDashboard(rs)).list();
    }

    /** 页签计数：目录与关键字同列表口径，不含状态筛选。 */
    public Map<String, Long> countByStatus(String q, boolean publishedOnly,
                                           List<Long> folderIds, boolean rootOnly) {
        Filter filter = filter(q, null, publishedOnly, folderIds, rootOnly);
        var spec = bind(jdbc.sql("SELECT d.status, COUNT(*) AS total FROM bi_dashboard d WHERE 1=1"
                + filter.where() + " GROUP BY d.status"), filter.params());
        Map<String, Long> counts = new LinkedHashMap<>();
        spec.query((rs, n) -> {
            counts.put(rs.getString("status"), rs.getLong("total"));
            return null;
        }).list();
        return counts;
    }

    /** 最近发布：按发布时间倒序，只取前 N 个。 */
    public List<BiDashboard> recentPublished(int limit) {
        return jdbc.sql(SELECT_DASHBOARD + " WHERE d.status = 'PUBLISHED' AND d.published_at IS NOT NULL"
                        + " ORDER BY d.published_at DESC, d.id DESC LIMIT :n")
                .param("n", limit)
                .query((rs, n) -> readDashboard(rs)).list();
    }

    /** 最近查看：按「这个人」的浏览记录倒序，别人看过不影响我的列表。 */
    public List<BiDashboard> recentViewed(String username, boolean publishedOnly, int limit) {
        var sql = new StringBuilder(SELECT_DASHBOARD
                + " JOIN bi_dashboard_view v ON v.dashboard_id = d.id WHERE v.username = :user");
        if (publishedOnly) {
            sql.append(" AND d.status = 'PUBLISHED'");
        }
        sql.append(" ORDER BY v.viewed_at DESC LIMIT :n");
        return jdbc.sql(sql.toString())
                .param("user", username == null ? "" : username)
                .param("n", limit)
                .query((rs, n) -> readDashboard(rs)).list();
    }

    /** 记一次浏览：同一个人重复打开只更新时间。 */
    public void recordView(long id, String username) {
        if (username == null || username.isBlank()) return;
        jdbc.sql("MERGE INTO bi_dashboard_view (dashboard_id, username, viewed_at) "
                        + "KEY (dashboard_id, username) VALUES (:id, :user, CURRENT_TIMESTAMP)")
                .param("id", id).param("user", username).update();
    }

    public BiDashboard dashboard(long id) {
        return jdbc.sql("""
                        SELECT d.*, (SELECT COUNT(*) FROM bi_dashboard_card c WHERE c.dashboard_id = d.id) AS card_count
                          FROM bi_dashboard d WHERE d.id = :id""")
                .param("id", id)
                .query((rs, n) -> readDashboard(rs)).optional()
                .orElseThrow(() -> new IllegalArgumentException("看板 " + id + " 不存在"));
    }

    public long create(String name, String description, String actor, Long folderId) {
        long id = nextId();
        jdbc.sql("""
                        INSERT INTO bi_dashboard (id, name, description, status, version, created_by, folder_id)
                        VALUES (:id, :name, :description, 'DRAFT', 1, :actor, :folderId)""")
                .param("id", id).param("name", name).param("description", description).param("actor", actor)
                .param("folderId", folderId)
                .update();
        return id;
    }

    /** 移动到文件夹；folderId 传 null 表示移回根目录。 */
    public void moveToFolder(long id, Long folderId) {
        jdbc.sql("UPDATE bi_dashboard SET folder_id = :folderId, updated_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("id", id).param("folderId", folderId).update();
    }

    public void updateMeta(long id, String name, String description) {
        jdbc.sql("""
                        UPDATE bi_dashboard
                           SET name = COALESCE(:name, name),
                               description = COALESCE(:description, description),
                               version = version + 1,
                               updated_at = CURRENT_TIMESTAMP
                         WHERE id = :id""")
                .param("id", id).param("name", name).param("description", description)
                .update();
    }

    /**
     * 只推进版本号，返回受影响行数。
     *
     * <p>0 行说明 version 对不上（别人先保存了）。乐观锁放在 SQL 的 WHERE 里而不是
     * 「先查再比再写」，否则两个并发保存都会读到同一个旧版本。
     */
    public int touchVersion(long id, int expectedVersion) {
        return jdbc.sql("""
                        UPDATE bi_dashboard SET version = version + 1, updated_at = CURRENT_TIMESTAMP
                         WHERE id = :id AND version = :version""")
                .param("id", id).param("version", expectedVersion)
                .update();
    }

    public void setStatus(long id, String status) {
        jdbc.sql("""
                        UPDATE bi_dashboard
                           SET status = :status,
                               published_at = CASE WHEN :status = 'PUBLISHED' THEN CURRENT_TIMESTAMP ELSE NULL END,
                               updated_at = CURRENT_TIMESTAMP
                         WHERE id = :id""")
                .param("id", id).param("status", status)
                .update();
    }

    public void delete(long id) {
        jdbc.sql("DELETE FROM bi_dashboard WHERE id = :id").param("id", id).update();
    }

    /** 引用了某个数据集的看板数量：删数据集前要拦住，否则图表会静默变空。 */
    public long referencingDashboards(long datasetId) {
        return jdbc.sql("SELECT COUNT(DISTINCT dashboard_id) FROM bi_dashboard_card WHERE dataset_id = :id")
                .param("id", datasetId).query(Long.class).single();
    }

    // ------------------------------------------------------------- folders

    public List<BiDashboardFolder> folders() {
        return jdbc.sql("SELECT * FROM bi_dashboard_folder ORDER BY name, id")
                .query((rs, n) -> new BiDashboardFolder(rs.getLong("id"), rs.getString("name"),
                        (Long) rs.getObject("parent_id")))
                .list();
    }

    public BiDashboardFolder folder(long id) {
        return jdbc.sql("SELECT * FROM bi_dashboard_folder WHERE id = :id").param("id", id)
                .query((rs, n) -> new BiDashboardFolder(rs.getLong("id"), rs.getString("name"),
                        (Long) rs.getObject("parent_id")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("文件夹 " + id + " 不存在"));
    }

    public long createFolder(String name, Long parentId) {
        long id = nextId();
        jdbc.sql("INSERT INTO bi_dashboard_folder (id, name, parent_id) VALUES (:id, :name, :parentId)")
                .param("id", id).param("name", name).param("parentId", parentId).update();
        return id;
    }

    public void renameFolder(long id, String name) {
        jdbc.sql("UPDATE bi_dashboard_folder SET name = :name, updated_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("id", id).param("name", name).update();
    }

    /**
     * 删除文件夹：子文件夹与其中的看板一并上移到父级，不删数据。
     *
     * <p>先读出 parentId 再改子级，否则 SQL 里自引用会读到已被改写的行。
     */
    public void deleteFolder(long id) {
        Long parentId = folder(id).parentId();
        jdbc.sql("UPDATE bi_dashboard_folder SET parent_id = :parentId WHERE parent_id = :id")
                .param("parentId", parentId).param("id", id).update();
        jdbc.sql("UPDATE bi_dashboard SET folder_id = :parentId WHERE folder_id = :id")
                .param("parentId", parentId).param("id", id).update();
        jdbc.sql("DELETE FROM bi_dashboard_folder WHERE id = :id").param("id", id).update();
    }

    // --------------------------------------------------------------- cards

    public List<BiCard> cards(long dashboardId) {
        return jdbc.sql("SELECT * FROM bi_dashboard_card WHERE dashboard_id = :id ORDER BY sort_order, id")
                .param("id", dashboardId)
                .query((rs, n) -> readCard(rs)).list();
    }

    // ------------------------------------------------------- published snapshot

    /** 发布时冻结的内容：卡片 + 看板筛选器。只读页只看这一份，草稿怎么改都不影响它。 */
    public record PublishedContent(List<BiCard> cards, List<Map<String, Object>> filters) {
    }

    public void savePublished(long dashboardId, List<BiCard> cards, List<Map<String, Object>> filters) {
        ObjectNode node = json.createObjectNode();
        node.set("cards", json.valueToTree(cards == null ? List.of() : cards));
        node.set("filters", json.valueToTree(filters == null ? List.of() : filters));
        jdbc.sql("UPDATE bi_dashboard SET published_json = :raw WHERE id = :id")
                .param("raw", node.toString()).param("id", dashboardId).update();
    }

    /**
     * 上次发布时冻结的内容。
     *
     * <p>返回 null 表示没发布过或快照损坏（老数据没有这一列的内容），调用方回退到草稿。
     */
    public PublishedContent published(long dashboardId) {
        String raw = jdbc.sql("SELECT published_json FROM bi_dashboard WHERE id = :id")
                .param("id", dashboardId).query(String.class).list().stream()
                .filter(value -> value != null).findFirst().orElse(null);
        if (raw == null || raw.isBlank()) return null;
        try {
            JsonNode node = json.readTree(raw);
            if (node == null || !node.has("cards")) return null;
            List<BiCard> cards = json.convertValue(node.get("cards"), new TypeReference<List<BiCard>>() { });
            List<Map<String, Object>> filters = node.has("filters")
                    ? json.convertValue(node.get("filters"), new TypeReference<List<Map<String, Object>>>() { })
                    : List.of();
            return new PublishedContent(cards, filters);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 整看板覆盖保存：先删后插。调用方负责先校验、再调用，并自行开事务。
     *
     * <p><b>已有卡片的 id 必须原样保留</b>：卡片 id 是看板筛选器
     * （{@code filters[].cardIds}）的唯一引用方式。以前每次保存都发新 id，
     * 用户调一次布局、改一次卡片，筛选器的「指定的卡片」范围就全部指向已删除的行，
     * 筛选静默失效——界面上筛了，数字和没筛一样。只有新增的卡片才分配新 id。
     */
    public List<BiCard> replaceCards(long dashboardId, List<BiCard> cards) {
        Set<Long> alive = new HashSet<>();
        List<BiCard> saved = new ArrayList<>();
        int order = 0;
        for (BiCard card : cards) {
            // id 已存在且属于这个看板才复用，否则（新增卡片、前端传来的脏 id）重新分配
            long id = card.id() != null && card.id() > 0 && belongsTo(dashboardId, card.id())
                    ? card.id()
                    : nextId();
            alive.add(id);
            jdbc.sql("""
                            MERGE INTO bi_dashboard_card
                                (id, dashboard_id, card_type, title, dataset_id, grid_x, grid_y, grid_w, grid_h,
                                 sort_order, config_json)
                            KEY (id)
                            VALUES (:id, :dashboardId, :type, :title, :datasetId, :x, :y, :w, :h, :order, :config)""")
                    .param("id", id)
                    .param("dashboardId", dashboardId)
                    .param("type", card.type())
                    .param("title", card.title())
                    .param("datasetId", card.datasetId())
                    .param("x", card.x()).param("y", card.y()).param("w", card.w()).param("h", card.h())
                    .param("order", order++)
                    .param("config", writeConfig(card.config()))
                    .update();
            saved.add(new BiCard(id, card.type(), card.title(), card.datasetId(),
                    card.x(), card.y(), card.w(), card.h(), card.config()));
        }
        // 只删这次没提交的卡片，即被用户删掉的那些
        for (Long existing : cardIds(dashboardId)) {
            if (alive.contains(existing)) continue;
            jdbc.sql("DELETE FROM bi_dashboard_card WHERE id = :id").param("id", existing).update();
        }
        return saved;
    }

    private boolean belongsTo(long dashboardId, long cardId) {
        Long found = jdbc.sql("SELECT dashboard_id FROM bi_dashboard_card WHERE id = :id")
                .param("id", cardId).query(Long.class).optional().orElse(null);
        return found != null && found == dashboardId;
    }

    private List<Long> cardIds(long dashboardId) {
        return jdbc.sql("SELECT id FROM bi_dashboard_card WHERE dashboard_id = :id")
                .param("id", dashboardId).query(Long.class).list();
    }

    /**
     * 把草稿恢复成发布快照。
     *
     * <p>卡片整批替换、筛选器覆盖；版本号 +1 让在别处开着的编辑器重新拉取。
     * {@code updated_at} 对齐 {@code published_at}：恢复之后草稿就等于发布内容，
     * 不该再显示「有改动」。
     */
    public void restoreDraft(long id, List<BiCard> cards, List<Map<String, Object>> filters) {
        replaceCards(id, cards);
        updateFilters(id, filters);
        jdbc.sql("""
                        UPDATE bi_dashboard
                           SET version = version + 1,
                               updated_at = COALESCE(published_at, CURRENT_TIMESTAMP)
                         WHERE id = :id""")
                .param("id", id).update();
    }

    /**
     * 给「已发布但还没有快照」的老看板补一份快照。
     *
     * <p>快照是这次改动才有的：老数据 status=PUBLISHED 但 published_json 为空，
     * 只读页只能退回草稿——那样一保存卡片就又「自动发布」了。启动时把当前内容冻结成基线，
     * 之后的编辑才会老老实实留在草稿里。
     *
     * @return 补了几条
     */
    public int backfillPublished() {
        List<Long> ids = jdbc.sql("SELECT id FROM bi_dashboard WHERE status = 'PUBLISHED' AND published_json IS NULL")
                .query(Long.class).list();
        int filled = 0;
        for (Long id : ids) {
            BiDashboard dashboard = dashboard(id);
            savePublished(id, cards(id), dashboard.filters());
            filled++;
        }
        return filled;
    }

    // ------------------------------------------------------------ internals

    private BiDashboard readDashboard(ResultSet rs) throws SQLException {
        return new BiDashboard(rs.getLong("id"), rs.getString("name"), rs.getString("description"),
                rs.getString("status"), rs.getInt("version"), rs.getString("created_by"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("published_at", OffsetDateTime.class),
                rs.getInt("card_count"),
                (Long) rs.getObject("folder_id"),
                parseFilters(rs.getString("filter_json")));
    }

    /** 看板级筛选器：存的就是一串 {datasetId, column, op, value}。 */
    private List<Map<String, Object>> parseFilters(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return json.readValue(raw, new TypeReference<List<Map<String, Object>>>() { });
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    public void updateFilters(long id, List<Map<String, Object>> filters) {
        String raw;
        try {
            raw = json.writeValueAsString(filters == null ? List.of() : filters);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("筛选条件序列化失败", e);
        }
        jdbc.sql("UPDATE bi_dashboard SET filter_json = :filters, updated_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("filters", raw).param("id", id).update();
    }

    /**
     * 字段改名后同步卡片配置与看板筛选器里的引用。
     *
     * <p>卡片和筛选器存的是字段名，不同步的话已经做好的图表会直接报「找不到字段」。
     * 只替换 {@code column} / {@code name} 这类字段引用键，不动筛选值——
     * 值里出现同名字符串很常见，跟着改会把过滤条件改坏。
     */
    public void renameField(long datasetId, String from, String to) {
        if (from == null || to == null || from.equals(to)) return;
        var cards = jdbc.sql("SELECT id, config_json FROM bi_dashboard_card WHERE dataset_id = :id")
                .param("id", datasetId)
                .query((rs, row) -> rawRow(rs.getLong("id"), rs.getString("config_json")))
                .list();
        for (Map<String, Object> card : cards) {
            String raw = String.valueOf(card.get("raw"));
            if (raw.isBlank()) continue;
            try {
                JsonNode tree = json.readTree(raw);
                if (tree == null || !replaceRefs(tree, from, to)) continue;
                jdbc.sql("UPDATE bi_dashboard_card SET config_json = :config WHERE id = :id")
                        .param("config", json.writeValueAsString(tree))
                        .param("id", card.get("id")).update();
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("卡片配置无法解析，字段改名中止：" + e.getOriginalMessage(), e);
            }
        }

        var dashboards = jdbc.sql("SELECT id, filter_json FROM bi_dashboard WHERE filter_json IS NOT NULL")
                .query((rs, row) -> rawRow(rs.getLong("id"), rs.getString("filter_json")))
                .list();
        for (Map<String, Object> dashboard : dashboards) {
            String raw = String.valueOf(dashboard.get("raw"));
            if (raw.isBlank()) continue;
            try {
                JsonNode tree = json.readTree(raw);
                if (tree == null || !renameFilterRefs(tree, datasetId, from, to)) continue;
                jdbc.sql("UPDATE bi_dashboard SET filter_json = :filters, updated_at = CURRENT_TIMESTAMP WHERE id = :id")
                        .param("filters", json.writeValueAsString(tree))
                        .param("id", dashboard.get("id")).update();
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("看板筛选器无法解析，字段改名中止：" + e.getOriginalMessage(), e);
            }
        }

        // 发布快照里也是同一批字段名：不同步的话，改名后已发布页上的图表会报「找不到字段」
        var published = jdbc.sql("SELECT id, published_json FROM bi_dashboard WHERE published_json IS NOT NULL")
                .query((rs, row) -> rawRow(rs.getLong("id"), rs.getString("published_json")))
                .list();
        for (Map<String, Object> dashboard : published) {
            String raw = String.valueOf(dashboard.get("raw"));
            if (raw.isBlank()) continue;
            try {
                JsonNode tree = json.readTree(raw);
                if (tree == null) continue;
                boolean changed = replaceRefs(tree.path("cards"), from, to);
                changed |= renameFilterRefs(tree.path("filters"), datasetId, from, to);
                if (!changed) continue;
                jdbc.sql("UPDATE bi_dashboard SET published_json = :raw WHERE id = :id")
                        .param("raw", json.writeValueAsString(tree))
                        .param("id", dashboard.get("id")).update();
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("发布快照无法解析，字段改名中止：" + e.getOriginalMessage(), e);
            }
        }
    }

    private static final List<String> FIELD_KEYS = List.of("column", "name", "fromColumn", "toColumn");

    private static Map<String, Object> rawRow(long id, String raw) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("raw", raw == null ? "" : raw);
        return row;
    }

    private static boolean replaceRefs(JsonNode node, String from, String to) {
        boolean changed = false;
        if (node instanceof ObjectNode object) {
            for (String key : FIELD_KEYS) {
                JsonNode value = object.get(key);
                if (value != null && value.isTextual() && from.equals(value.asText())) {
                    object.put(key, to);
                    changed = true;
                }
            }
            // 计算字段的表达式用 {字段名} 引用原始列，改名时一起替换
            JsonNode expr = object.get("expr");
            if (expr != null && expr.isTextual() && expr.asText().contains("{" + from + "}")) {
                object.put("expr", expr.asText().replace("{" + from + "}", "{" + to + "}"));
                changed = true;
            }
            for (JsonNode child : object) {
                changed |= replaceRefs(child, from, to);
            }
        } else if (node instanceof ArrayNode array) {
            for (JsonNode child : array) {
                changed |= replaceRefs(child, from, to);
            }
        }
        return changed;
    }

    /** 筛选器按 datasetId 归属，只有作用在同一数据集上的字段引用才改。 */
    private static boolean renameFilterRefs(JsonNode node, long datasetId, String from, String to) {
        boolean changed = false;
        if (node instanceof ArrayNode array) {
            for (JsonNode filter : array) {
                if (!(filter instanceof ObjectNode object)) continue;
                JsonNode owner = object.get("datasetId");
                if (owner == null || owner.isNull() || owner.asLong() != datasetId) continue;
                JsonNode column = object.get("column");
                if (column != null && column.isTextual() && from.equals(column.asText())) {
                    object.put("column", to);
                    changed = true;
                }
                JsonNode conditions = object.get("conditions");
                if (conditions instanceof ArrayNode list) {
                    for (JsonNode condition : list) {
                        if (!(condition instanceof ObjectNode item)) continue;
                        JsonNode itemColumn = item.get("column");
                        if (itemColumn != null && itemColumn.isTextual() && from.equals(itemColumn.asText())) {
                            item.put("column", to);
                            changed = true;
                        }
                    }
                }
            }
        }
        return changed;
    }

    private BiCard readCard(ResultSet rs) throws SQLException {
        return new BiCard(rs.getLong("id"), rs.getString("card_type"), rs.getString("title"),
                (Long) rs.getObject("dataset_id"),
                rs.getInt("grid_x"), rs.getInt("grid_y"), rs.getInt("grid_w"), rs.getInt("grid_h"),
                parseConfig(rs.getString("config_json")));
    }

    private Map<String, Object> parseConfig(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = json.readValue(raw, new TypeReference<LinkedHashMap<String, Object>>() {
            });
            return parsed == null ? Map.of() : parsed;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("卡片配置无法解析：" + e.getOriginalMessage(), e);
        }
    }

    private String writeConfig(Map<String, Object> config) {
        try {
            return json.writeValueAsString(config == null ? Map.of() : config);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("卡片配置无法序列化", e);
        }
    }

    private long nextId() {
        return jdbc.sql("SELECT NEXT VALUE FOR cdc_config_id").query(Long.class).single();
    }
}
