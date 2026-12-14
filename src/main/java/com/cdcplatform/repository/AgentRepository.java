package com.cdcplatform.repository;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.config.SecretCipher;
import com.cdcplatform.model.agent.AgentModels.AgentModel;
import com.cdcplatform.model.agent.AgentModels.Attachment;
import com.cdcplatform.model.agent.AgentModels.Config;
import com.cdcplatform.model.agent.AgentModels.Conversation;
import com.cdcplatform.model.agent.AgentModels.Folder;
import com.cdcplatform.model.agent.AgentModels.Message;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * 智能体会话持久层。与项目里其它 repository 一样手写 JdbcClient：
 * ID 取自 cdc_config_id 序列，时间戳交给 SQL 侧。
 */
@Repository
public class AgentRepository {
    private final JdbcClient jdbc;
    private final AgentProperties properties;

    public AgentRepository(JdbcClient jdbc, AgentProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    public long nextId() {
        return jdbc.sql("SELECT NEXT VALUE FOR cdc_config_id").query(Long.class).single();
    }

    // ------------------------------------------------------------ conversations

    public List<Conversation> conversations(long ownerId, String keyword, int page, int size) {
        // 浮窗会话也要出现在左侧会话树里（按 context_key 分组），所以不再按 [FLOAT] 前缀过滤
        String where = " WHERE c.owner_id = :owner";
        var spec = jdbc.sql("SELECT c.* FROM agent_conversation c" + where
                        + (keyword == null || keyword.isBlank() ? "" : " AND LOWER(c.title) LIKE :keyword")
                        + " ORDER BY c.updated_at DESC, c.id DESC LIMIT :limit OFFSET :offset")
                .param("owner", ownerId);
        if (keyword != null && !keyword.isBlank()) spec = spec.param("keyword", "%" + keyword.toLowerCase() + "%");
        return spec.param("limit", size).param("offset", page * size)
                .query((rs, n) -> readConversation(rs)).list();
    }

    public long countConversations(long ownerId, String keyword) {
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        // 与 conversations 保持一致：浮窗会话也计入总数，否则树里分页数对不上
        var spec = jdbc.sql("SELECT COUNT(*) FROM agent_conversation c WHERE c.owner_id = :owner"
                        + (hasKeyword ? " AND LOWER(c.title) LIKE :keyword" : ""))
                .param("owner", ownerId);
        if (hasKeyword) spec = spec.param("keyword", "%" + keyword.toLowerCase() + "%");
        return spec.query(Long.class).single();
    }

    public Optional<Conversation> conversation(long id, long ownerId) {
        return jdbc.sql("SELECT * FROM agent_conversation WHERE id = :id AND owner_id = :owner")
                .param("id", id).param("owner", ownerId)
                .query((rs, n) -> readConversation(rs)).optional();
    }

    public void createConversation(long id, long ownerId, String title, Long folderId) {
        createConversation(id, ownerId, title, folderId, null);
    }

    /** contextKey 用于浮窗按页面归集历史会话；普通对话传 null。 */
    public void createConversation(long id, long ownerId, String title, Long folderId, String contextKey) {
        jdbc.sql("""
                INSERT INTO agent_conversation(id, owner_id, title, message_count, folder_id, context_key)
                VALUES (:id, :owner, :title, 0, :folder, :context)
                """).param("id", id).param("owner", ownerId).param("title", title)
                .param("folder", folderId).param("context", contextKey).update();
    }

    /** 某个页面上下文下的会话，最近的在前。 */
    public List<Conversation> conversationsByContext(long ownerId, String contextKey, int limit) {
        return jdbc.sql("""
                SELECT * FROM agent_conversation
                WHERE owner_id = :owner AND context_key = :context
                ORDER BY updated_at DESC, id DESC LIMIT :limit
                """).param("owner", ownerId).param("context", contextKey).param("limit", limit)
                .query((rs, n) -> readConversation(rs)).list();
    }

    public void renameConversation(long id, long ownerId, String title) {
        jdbc.sql("UPDATE agent_conversation SET title = :title, updated_at = CURRENT_TIMESTAMP WHERE id = :id AND owner_id = :owner")
                .param("id", id).param("owner", ownerId).param("title", title).update();
    }

    public void deleteConversation(long id, long ownerId) {
        jdbc.sql("DELETE FROM agent_conversation WHERE id = :id AND owner_id = :owner")
                .param("id", id).param("owner", ownerId).update();
    }

    /** 只在第一条消息时定标题，之后用户改名不会被覆盖。 */
    public void titleIfEmpty(long id, String title) {
        jdbc.sql("UPDATE agent_conversation SET title = :title WHERE id = :id AND message_count = 0")
                .param("id", id).param("title", title).update();
    }

    private static Conversation readConversation(ResultSet rs) throws SQLException {
        return new Conversation(rs.getLong("id"), rs.getString("title"), rs.getInt("message_count"),
                rs.getObject("created_at", java.time.OffsetDateTime.class),
                rs.getObject("updated_at", java.time.OffsetDateTime.class),
                rs.getObject("last_message_at", java.time.OffsetDateTime.class),
                rs.getObject("folder_id", Long.class),
                rs.getString("context_key"));
    }

    // ------------------------------------------------------------ messages

    public List<Message> messages(long conversationId) {
        return jdbc.sql("SELECT * FROM agent_message WHERE conversation_id = :id ORDER BY id")
                .param("id", conversationId).query((rs, n) -> readMessage(rs)).list();
    }

    public Optional<Message> message(long id) {
        return jdbc.sql("SELECT * FROM agent_message WHERE id = :id")
                .param("id", id).query((rs, n) -> readMessage(rs)).optional();
    }

    public void insertMessage(long id, long conversationId, String role, String content,
                              String status, String model) {
        jdbc.sql("""
                INSERT INTO agent_message(id, conversation_id, role, content, status, model)
                VALUES (:id, :conv, :role, :content, :status, :model)
                """).param("id", id).param("conv", conversationId).param("role", role)
                .param("content", content == null ? "" : content).param("status", status)
                .param("model", model).update();
        jdbc.sql("""
                UPDATE agent_conversation
                   SET message_count = message_count + 1, updated_at = CURRENT_TIMESTAMP,
                       last_message_at = CURRENT_TIMESTAMP
                 WHERE id = :id
                """).param("id", conversationId).update();
    }

    /** 流式结果只在结束时写一次；usage 可能为 null（网关不回）。 */
    public void finishMessage(long id, String content, String status, String errorMessage,
                              Integer promptTokens, Integer completionTokens, Integer totalTokens,
                              String reasoning) {
        jdbc.sql("""
                UPDATE agent_message
                   SET content = :content, status = :status, error_message = :error,
                       prompt_tokens = :pin, completion_tokens = :pout, total_tokens = :total,
                       reasoning = :reasoning, completed_at = CURRENT_TIMESTAMP
                 WHERE id = :id
                """).param("id", id).param("content", content == null ? "" : content)
                .param("status", status).param("error", errorMessage)
                .param("pin", promptTokens).param("pout", completionTokens).param("total", totalTokens)
                .param("reasoning", reasoning == null ? "" : reasoning).update();
    }

    /** 搜索结果与消息一起落库：刷新页面后「搜索了 N 个网页」入口还在。 */
    public void saveSearch(long id, String json) {
        jdbc.sql("UPDATE agent_message SET search_json = :json WHERE id = :id")
                .param("id", id).param("json", json == null ? "" : json).update();
    }

    /** 工具调用过程落库：刷新页面后仍能看到「调用了哪些工具、生成了哪些提案」。 */
    public void saveTools(long id, String json) {
        jdbc.sql("UPDATE agent_message SET tool_json = :json WHERE id = :id")
                .param("id", id).param("json", json == null ? "" : json).update();
    }

    /** 页面上下文落库：重试/重生成时还原看板、模式与搜索开关。 */
    public void saveContext(long id, String json) {
        jdbc.sql("UPDATE agent_message SET context_json = :json WHERE id = :id")
                .param("id", id).param("json", json == null ? "" : json).update();
    }

    /** 服务重启后内存里的流全丢了：把残留的 STREAMING 标成失败，让前端提示重试。 */
    public int markStaleStreamingFailed() {
        return jdbc.sql("""
                UPDATE agent_message SET status = 'FAILED',
                       error_message = '服务重启，生成已中断，可重试', completed_at = CURRENT_TIMESTAMP
                 WHERE status = 'STREAMING'
                """).update();
    }

    /** 同一会话只允许一条在生成中。 */
    public boolean hasStreaming(long conversationId) {
        return jdbc.sql("SELECT COUNT(*) FROM agent_message WHERE conversation_id = :id AND status = 'STREAMING'")
                .param("id", conversationId).query(Long.class).single() > 0;
    }

    private static Message readMessage(ResultSet rs) throws SQLException {
        return new Message(rs.getLong("id"), rs.getLong("conversation_id"), rs.getString("role"),
                rs.getString("content"), rs.getString("status"), rs.getString("error_message"),
                rs.getString("model"), (Integer) rs.getObject("prompt_tokens"),
                (Integer) rs.getObject("completion_tokens"), (Integer) rs.getObject("total_tokens"),
                rs.getObject("created_at", java.time.OffsetDateTime.class),
                rs.getObject("completed_at", java.time.OffsetDateTime.class),
                rs.getString("reasoning"), rs.getString("search_json"),
                rs.getString("attachments_json"), rs.getString("tool_json"),
                rs.getString("context_json"));
    }

    // ------------------------------------------------------------ attachments

    public void saveAttachment(Attachment item, long ownerId, String storagePath) {
        jdbc.sql("""
                INSERT INTO agent_attachment(id, owner_id, file_name, content_type, size_bytes, storage_path)
                VALUES (:id, :owner, :name, :type, :size, :path)
                """).param("id", item.id()).param("owner", ownerId).param("name", item.name())
                .param("type", item.contentType()).param("size", item.size()).param("path", storagePath).update();
    }

    public Optional<Attachment> attachment(long id, long ownerId) {
        return jdbc.sql("""
                SELECT id, file_name, content_type, size_bytes, storage_path FROM agent_attachment
                 WHERE id = :id AND owner_id = :owner
                """).param("id", id).param("owner", ownerId)
                .query((rs, n) -> new Attachment(rs.getLong("id"), rs.getString("file_name"),
                        rs.getString("content_type"), rs.getLong("size_bytes"),
                        "/api/agent/attachments/" + rs.getLong("id") + "/download"))
                .optional();
    }

    public Optional<String> attachmentPath(long id, long ownerId) {
        return jdbc.sql("SELECT storage_path FROM agent_attachment WHERE id = :id AND owner_id = :owner")
                .param("id", id).param("owner", ownerId).query(String.class).optional();
    }

    /** 把附件清单随消息落库，刷新后前端仍能展示缩略图与下载入口。 */
    public void saveAttachments(long messageId, String json) {
        jdbc.sql("UPDATE agent_message SET attachments_json = :json WHERE id = :id")
                .param("id", messageId).param("json", json == null ? "" : json).update();
    }

    /** 把会话移动到某个项目文件夹；folderId 为空表示移到「未分类」。 */
    public void moveConversation(long id, long ownerId, Long folderId) {
        jdbc.sql("UPDATE agent_conversation SET folder_id = :folder, updated_at = CURRENT_TIMESTAMP WHERE id = :id AND owner_id = :owner")
                .param("id", id).param("owner", ownerId).param("folder", folderId).update();
    }

    // ------------------------------------------------------------ folders

    public List<Folder> folders(long ownerId) {
        return jdbc.sql("SELECT id, name, parent_id FROM agent_folder WHERE owner_id = :owner ORDER BY name")
                .param("owner", ownerId)
                .query((rs, n) -> new Folder(rs.getLong("id"), rs.getString("name"),
                        rs.getObject("parent_id", Long.class))).list();
    }

    public Optional<Folder> folder(long id, long ownerId) {
        return jdbc.sql("SELECT id, name, parent_id FROM agent_folder WHERE id = :id AND owner_id = :owner")
                .param("id", id).param("owner", ownerId)
                .query((rs, n) -> new Folder(rs.getLong("id"), rs.getString("name"),
                        rs.getObject("parent_id", Long.class))).optional();
    }

    public void createFolder(long id, long ownerId, String name, Long parentId) {
        jdbc.sql("INSERT INTO agent_folder(id, owner_id, name, parent_id) VALUES (:id, :owner, :name, :parent)")
                .param("id", id).param("owner", ownerId).param("name", name).param("parent", parentId).update();
    }

    public void renameFolder(long id, long ownerId, String name) {
        jdbc.sql("UPDATE agent_folder SET name = :name WHERE id = :id AND owner_id = :owner")
                .param("id", id).param("owner", ownerId).param("name", name).update();
    }

    /** 删文件夹前先把里面的会话上移到父级，避免直接 ON DELETE SET NULL 丢掉归属层级。 */
    public void deleteFolder(long id, long ownerId) {
        Folder folder = folder(id, ownerId).orElse(null);
        if (folder == null) return;
        jdbc.sql("UPDATE agent_conversation SET folder_id = :parent WHERE folder_id = :id")
                .param("id", id).param("parent", folder.parentId()).update();
        jdbc.sql("UPDATE agent_folder SET parent_id = :parent WHERE parent_id = :id")
                .param("id", id).param("parent", folder.parentId()).update();
        jdbc.sql("DELETE FROM agent_folder WHERE id = :id AND owner_id = :owner")
                .param("id", id).param("owner", ownerId).update();
    }

    // ------------------------------------------------------------ config

    public Config config() {
        var row = jdbc.sql("SELECT * FROM agent_config WHERE id = 1").query((rs, n) -> new Config(
                rs.getBoolean("enabled"), rs.getString("base_url"), SecretCipher.decrypt(rs.getString("api_key")),
                rs.getString("model"), rs.getInt("max_tokens"), rs.getInt("timeout_seconds"))).optional();
        Config global = row.orElseGet(() -> new Config(properties.isEnabled(), properties.getBaseUrl(),
                properties.getApiKey(), properties.getModel(), properties.getMaxTokens(),
                properties.getTimeoutSeconds()));
        // 有模型列表后以启用项为准；没有（升级前）就沿用 agent_config 的单行配置
        return activeModel()
                .map(item -> new Config(global.enabled(), item.baseUrl(), item.apiKey(), item.model(),
                        global.maxTokens(), global.timeoutSeconds(), item.type(), item.command(),
                        item.contextWindow()))
                .orElse(global);
    }

    // ---------- 多模型配置 ----------

    private static AgentModel readModel(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new AgentModel(rs.getLong("id"), rs.getString("name"), rs.getString("type"),
                rs.getString("base_url"), SecretCipher.decrypt(rs.getString("api_key")), rs.getString("model"),
                rs.getString("command"), rs.getBoolean("enabled"), rs.getInt("sort_order"),
                rs.getString("context_window"));
    }

    public List<AgentModel> models() {
        return jdbc.sql("SELECT * FROM agent_model ORDER BY sort_order, id")
                .query((rs, n) -> readModel(rs)).list();
    }

    public java.util.Optional<AgentModel> model(long id) {
        return jdbc.sql("SELECT * FROM agent_model WHERE id = :id").param("id", id)
                .query((rs, n) -> readModel(rs)).optional();
    }

    /** 当前启用的模型；同一时间只有一条 enabled。 */
    public java.util.Optional<AgentModel> activeModel() {
        return jdbc.sql("SELECT * FROM agent_model WHERE enabled = TRUE ORDER BY sort_order, id LIMIT 1")
                .query((rs, n) -> readModel(rs)).optional();
    }

    public void createModel(AgentModel item) {
        jdbc.sql("""
                INSERT INTO agent_model (id, name, type, base_url, api_key, model, command, enabled, sort_order, context_window)
                VALUES (:id, :name, :type, :base, :key, :model, :command, :enabled, :sort, :ctx)
                """).param("id", item.id()).param("name", item.name()).param("type", item.type())
                .param("base", item.baseUrl()).param("key", SecretCipher.encrypt(item.apiKey() == null ? "" : item.apiKey()))
                .param("model", item.model()).param("command", item.command())
                .param("enabled", item.enabled()).param("sort", item.sortOrder())
                .param("ctx", item.contextWindow() == null ? "" : item.contextWindow()).update();
    }

    public void updateModel(AgentModel item) {
        jdbc.sql("""
                UPDATE agent_model SET name = :name, type = :type, base_url = :base, api_key = :key,
                       model = :model, command = :command, sort_order = :sort, context_window = :ctx
                WHERE id = :id
                """).param("id", item.id()).param("name", item.name()).param("type", item.type())
                .param("base", item.baseUrl()).param("key", SecretCipher.encrypt(item.apiKey() == null ? "" : item.apiKey()))
                .param("model", item.model()).param("command", item.command())
                .param("sort", item.sortOrder())
                .param("ctx", item.contextWindow() == null ? "" : item.contextWindow()).update();
    }

    public void deleteModel(long id) {
        jdbc.sql("DELETE FROM agent_model WHERE id = :id").param("id", id).update();
    }

    /** 一条语句完成「只启用这一个」，避免两步之间的空窗。 */
    public void enableModel(long id) {
        jdbc.sql("UPDATE agent_model SET enabled = (id = :id)").param("id", id).update();
    }

    public void saveConfig(Config config) {
        jdbc.sql("""
                MERGE INTO agent_config (id, enabled, base_url, api_key, model, max_tokens, timeout_seconds, updated_at)
                KEY (id) VALUES (1, :enabled, :base, :key, :model, :tokens, :timeout, CURRENT_TIMESTAMP)
                """).param("enabled", config.enabled()).param("base", config.baseUrl())
                .param("key", SecretCipher.encrypt(config.apiKey() == null ? "" : config.apiKey()))
                .param("model", config.model()).param("tokens", config.maxTokens())
                .param("timeout", config.timeoutSeconds()).update();
    }
}
