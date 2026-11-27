package com.cdcplatform.model.agent;

import java.time.OffsetDateTime;

/** 智能体应用的传输对象。放在一个文件里，字段少、改起来集中。 */
public final class AgentModels {
    private AgentModels() {}

    public record Conversation(long id, String title, int messageCount,
                               OffsetDateTime createdAt, OffsetDateTime updatedAt,
                               OffsetDateTime lastMessageAt, Long folderId) {}

    public record Folder(long id, String name, Long parentId) {}

    public record Message(long id, long conversationId, String role, String content,
                          String status, String errorMessage, String model,
                          Integer promptTokens, Integer completionTokens, Integer totalTokens,
                          OffsetDateTime createdAt, OffsetDateTime completedAt, String reasoning) {}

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
