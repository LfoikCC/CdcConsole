package com.cdcplatform.service.bi;

import com.cdcplatform.repository.BiDashboardRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 启动时给老看板补发布快照。
 *
 * <p>发布快照是后加的：之前「发布」只是把 status 改成 PUBLISHED，只读页读的是同一批卡片行，
 * 所以编辑器一保存就等于发布了。升级后已发布但 published_json 为空的看板会退回草稿内容，
 * 这里按「当前内容」冻结一份基线，之后编辑才不会漏到发布页。
 *
 * <p>只补一次：补过之后 published_json 不为空，下次启动不会再动。
 */
@Component
public class BiPublishedSnapshotBackfill {

    private static final Logger log = LoggerFactory.getLogger(BiPublishedSnapshotBackfill.class);

    private final BiDashboardRepository dashboards;

    public BiPublishedSnapshotBackfill(BiDashboardRepository dashboards) {
        this.dashboards = dashboards;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        try {
            int filled = dashboards.backfillPublished();
            if (filled > 0) {
                log.info("已为 {} 个已发布看板补齐发布快照", filled);
            }
        } catch (RuntimeException e) {
            // 补不上不该拖垮启动：只读页会退回草稿，下次启动还会再试
            log.warn("补齐发布快照失败：{}", e.getMessage());
        }
    }
}
