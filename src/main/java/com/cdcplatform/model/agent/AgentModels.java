package com.cdcplatform.model.agent;

import java.time.OffsetDateTime;
import java.util.List;

/** 智能体应用的传输对象。放在一个文件里，字段少、改起来集中。 */
public final class AgentModels {
    private AgentModels() {}

    /**
     * 会话。
     *
     * <p>contextKey 标识来源：浮窗会话是 {@code d-<看板ID>}（某个看板）或 {@code general}（通用），
     * 普通会话为 null。左侧会话树用它把浮窗会话按看板分组展示。
     */
    public record Conversation(long id, String title, int messageCount,
                               OffsetDateTime createdAt, OffsetDateTime updatedAt,
                               OffsetDateTime lastMessageAt, Long folderId, String contextKey) {}

    public record Folder(long id, String name, Long parentId) {}

    /** 上传到服务器的附件；url 是下载接口，不暴露磁盘路径。 */
    public record Attachment(long id, String name, String contentType, long size, String url) {}

    public record Message(long id, long conversationId, String role, String content,
                          String status, String errorMessage, String model,
                          Integer promptTokens, Integer completionTokens, Integer totalTokens,
                          OffsetDateTime createdAt, OffsetDateTime completedAt, String reasoning,
                          String searchJson, String attachmentsJson,
                          String toolJson, String contextJson) {
        /** 兼容旧调用：不含工具事件与页面上下文。 */
        public Message(long id, long conversationId, String role, String content,
                       String status, String errorMessage, String model,
                       Integer promptTokens, Integer completionTokens, Integer totalTokens,
                       OffsetDateTime createdAt, OffsetDateTime completedAt, String reasoning,
                       String searchJson, String attachmentsJson) {
            this(id, conversationId, role, content, status, errorMessage, model,
                    promptTokens, completionTokens, totalTokens, createdAt, completedAt, reasoning,
                    searchJson, attachmentsJson, null, null);
        }
    }

    /** 搜索结果的抓取正文，只有前几条会有；旧数据反序列化时为 null。 */
    public record SearchResult(String title, String url, String snippet, String source, String date,
                               String content) {
        /** 兼容只产出摘要的解析器与旧 JSON。 */
        public SearchResult(String title, String url, String snippet, String source, String date) {
            this(title, url, snippet, source, date, null);
        }

        public SearchResult withContent(String value) {
            return new SearchResult(title, url, snippet, source, date, value);
        }
    }

    /** status 为 null 表示旧数据，按 results 是否为空推断。 */
    public record SearchPayload(String query, List<SearchResult> results, String status) {
        public SearchPayload(String query, List<SearchResult> results) {
            this(query, results, null);
        }
    }

    /** 一次联网搜索的结果状态，供提示词与前端区分「没搜到」和「搜挂了」。 */
    public enum SearchStatus { OK, EMPTY, FAILED, DISABLED }

    /** 一个可选的模型配置；type=api 走 OpenAI 兼容接口，type=cli 走本机 CodeBuddy CLI。 */
    public record AgentModel(long id, String name, String type, String baseUrl, String apiKey,
                             String model, String command, boolean enabled, int sortOrder,
                             String contextWindow) {
        public AgentModel(long id, String name, String type, String baseUrl, String apiKey,
                          String model, String command, boolean enabled, int sortOrder) {
            this(id, name, type, baseUrl, apiKey, model, command, enabled, sortOrder, "");
        }

        public boolean isCli() { return "cli".equalsIgnoreCase(type); }

        /** 列表接口用：不回传密钥，只说明是否已设置。 */
        public java.util.Map<String, Object> publicView() {
            java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", id);
            row.put("name", name);
            row.put("type", isCli() ? "cli" : "api");
            row.put("baseUrl", baseUrl == null ? "" : baseUrl);
            row.put("model", model == null ? "" : model);
            row.put("command", command == null ? "" : command);
            row.put("enabled", enabled);
            row.put("sortOrder", sortOrder);
            row.put("contextWindow", contextWindow == null ? "" : contextWindow);
            row.put("hasKey", apiKey != null && !apiKey.isBlank());
            return row;
        }
    }

    public record Config(boolean enabled, String baseUrl, String apiKey, String model,
                         int maxTokens, int timeoutSeconds, String type, String command,
                         String contextWindow) {
        /** 兼容旧调用：默认走 OpenAI 兼容接口。 */
        public Config(boolean enabled, String baseUrl, String apiKey, String model,
                      int maxTokens, int timeoutSeconds) {
            this(enabled, baseUrl, apiKey, model, maxTokens, timeoutSeconds, "api", "", "");
        }

        public Config(boolean enabled, String baseUrl, String apiKey, String model,
                      int maxTokens, int timeoutSeconds, String type, String command) {
            this(enabled, baseUrl, apiKey, model, maxTokens, timeoutSeconds, type, command, "");
        }

        public boolean isCli() { return "cli".equalsIgnoreCase(type); }
        /** 对外只回掩码，不把密钥发到浏览器。 */
        public MapView publicView() {
            return new MapView(enabled, baseUrl, mask(apiKey), model, maxTokens, timeoutSeconds,
                    apiKey != null && !apiKey.isBlank(), contextWindow);
        }
    }

    public record MapView(boolean enabled, String baseUrl, String apiKeyMasked, String model,
                          int maxTokens, int timeoutSeconds, boolean apiKeyConfigured,
                          String contextWindow) {}

    private static String mask(String key) {
        if (key == null || key.isBlank()) return "";
        String value = key.trim();
        if (value.length() <= 7) return "*".repeat(value.length());
        return value.substring(0, 3) + "*".repeat(Math.min(12, value.length() - 7)) + value.substring(value.length() - 4);
    }
}
