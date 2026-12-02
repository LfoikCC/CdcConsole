package com.cdcplatform.model.agent;

import java.time.OffsetDateTime;

/**
 * AI 产出的「待执行方案」。工具只负责生成它，真正的写库只发生在 confirm 接口。
 *
 * <p>args_json 存确认时重放用的完整入参（不是增量补丁），preview_json 存给前端渲染的预览。
 */
public record AgentProposal(long id, long messageId, long conversationId, long ownerId,
                            String toolName, String kind, String targetType, Long targetId,
                            Integer baseVersion, String argsJson, String previewJson,
                            String status, String resultJson, String errorMessage,
                            String createdBy, OffsetDateTime createdAt, OffsetDateTime expiresAt,
                            String confirmedBy, OffsetDateTime confirmedAt) {

    public boolean pending() { return "PENDING".equals(status); }

    public boolean expired() { return expiresAt != null && OffsetDateTime.now().isAfter(expiresAt); }
}
