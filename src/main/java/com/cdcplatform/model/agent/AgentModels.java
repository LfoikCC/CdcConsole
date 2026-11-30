package com.cdcplatform.model.agent;

import java.time.OffsetDateTime;
import java.util.List;

/** 智能体应用的传输对象。放在一个文件里，字段少、改起来集中。 */
public final class AgentModels {
    private AgentModels() {}

    public record Conversation(long id, String title, int messageCount,
                               OffsetDateTime createdAt, OffsetDateTime updatedAt,
                               OffsetDateTime lastMessageAt, Long folderId) {}

    public record Folder(long id, String name, Long parentId) {}

    /** 上传到服务器的附件；url 是下载接口，不暴露磁盘路径。 */
    public record Attachment(long id, String name, String contentType, long size, String url) {}

    public record Message(long id, long conversationId, String role, String content,
                          String status, String errorMessage, String model,
                          Integer promptTokens, Integer completionTokens, Integer totalTokens,
                          OffsetDateTime createdAt, OffsetDateTime completedAt, String reasoning,
                          String searchJson, String attachmentsJson) {}

    public record SearchResult(String title, String url, String snippet, String source, String date) {}

    public record SearchPayload(String query, List<SearchResult> results) {}

    public record Config(boolean enabled, String baseUrl, String apiKey, String model,
                         int maxTokens, int timeoutSeconds) {
        /** 对外只回掩码，不把密钥发到浏览器。 */
        public MapView publicView() {
            return new MapView(enabled, baseUrl, mask(apiKey), model, maxTokens, timeoutSeconds,
                    apiKey != null && !apiKey.isBlank());
        }
    }

    public record MapView(boolean enabled, String baseUrl, String apiKeyMasked, String model,
                          int maxTokens, int timeoutSeconds, boolean apiKeyConfigured) {}

    private static String mask(String key) {
        if (key == null || key.isBlank()) return "";
        String value = key.trim();
        if (value.length() <= 7) return "*".repeat(value.length());
        return value.substring(0, 3) + "*".repeat(Math.min(12, value.length() - 7)) + value.substring(value.length() - 4);
    }
}
