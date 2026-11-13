package com.cdcplatform.model.dev;

import java.time.OffsetDateTime;

/**
 * 一条数据流。图本体在 {@code graphJson} 里，见 {@link DevGraph}。
 *
 * <p>调度字段直接挂在这里：一条数据流最多一套调度，单独建表只会多一次 join。
 * {@code schedulePendingAt} 非空表示「已到点但上一次还在跑」，等运行结束后补跑一次。
 */
public record DevFlow(long id, String name, String description, String status, String graphJson,
                      int version, String lastRunStatus, OffsetDateTime lastRunAt, long lastRunRows,
                      String createdBy, OffsetDateTime createdAt, OffsetDateTime updatedAt, Long folderId,
                      String scheduleType, String scheduleCron, Long scheduleIntervalSeconds,
                      boolean scheduleEnabled, OffsetDateTime scheduleNextRunAt,
                      OffsetDateTime schedulePendingAt, long scheduleRevision,
                      String scheduleError, OffsetDateTime scheduleErrorAt) {

    /** 有没有配过调度（停用也算配过，只是 enabled=false）。 */
    public boolean hasSchedule() {
        return scheduleType != null && !scheduleType.isBlank();
    }
}
