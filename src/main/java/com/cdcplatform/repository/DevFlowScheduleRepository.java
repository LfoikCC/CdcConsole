package com.cdcplatform.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 数据流调度的读写。
 *
 * <p>所有「抢占」都是条件更新：带上 {@code schedule_revision}，更新到 0 行说明别人先抢到了。
 * 这样多实例部署时也不会同一条数据流被触发两次，而且不需要额外的锁表或分布式锁。
 */
@Repository
public class DevFlowScheduleRepository {

    private final JdbcClient jdbc;

    public DevFlowScheduleRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 一条到期待触发的调度；{@code busy} 表示该数据流还有 RUNNING 的运行。 */
    public record DueFlow(long id, String name, String scheduleType, String scheduleCron,
                          Long scheduleIntervalSeconds, long revision, OffsetDateTime nextRunAt,
                          OffsetDateTime pendingAt, boolean busy) {
    }

    /**
     * 到期候选：{@code pending_at} 非空（排队中）或 {@code next_run_at} 已到。
     *
     * <p>按「待执行时间、id」排序，先到期的先跑；再按空闲许可截断由调用方决定。
     * 停用或没有 expression 的行自然没有 next_run_at，不会进结果集。
     */
    public List<DueFlow> due(OffsetDateTime now, int limit) {
        return jdbc.sql("""
                        SELECT f.id, f.name, f.schedule_type, f.schedule_cron, f.schedule_interval_seconds,
                               f.schedule_revision, f.schedule_next_run_at, f.schedule_pending_at,
                               CASE WHEN EXISTS (SELECT 1 FROM dev_flow_run r
                                                  WHERE r.flow_id = f.id AND r.status = 'RUNNING')
                                    THEN TRUE ELSE FALSE END AS busy
                          FROM dev_flow f
                         WHERE f.schedule_enabled = TRUE
                           AND (f.schedule_pending_at IS NOT NULL
                                OR (f.schedule_next_run_at IS NOT NULL AND f.schedule_next_run_at <= :now))
                         ORDER BY COALESCE(f.schedule_pending_at, f.schedule_next_run_at), f.id
                         LIMIT :limit
                        """)
                .param("now", now).param("limit", Math.max(1, limit))
                .query((rs, row) -> new DueFlow(rs.getLong("id"), rs.getString("name"),
                        rs.getString("schedule_type"), rs.getString("schedule_cron"),
                        nullableLong(rs, "schedule_interval_seconds"), rs.getLong("schedule_revision"),
                        rs.getObject("schedule_next_run_at", OffsetDateTime.class),
                        rs.getObject("schedule_pending_at", OffsetDateTime.class),
                        rs.getBoolean("busy")))
                .list();
    }

    /**
     * 抢一条到期调度：推进 next、清 pending、revision+1。
     *
     * @return true 表示抢到了；false 表示这一轮被别人（另一个实例/上一次 tick）先处理了
     */
    public boolean claim(long flowId, long expectedRevision, OffsetDateTime nextRunAt) {
        return jdbc.sql("""
                        UPDATE dev_flow
                           SET schedule_next_run_at = :next,
                               schedule_pending_at = NULL,
                               schedule_revision = schedule_revision + 1,
                               schedule_error = NULL,
                               schedule_error_at = NULL
                         WHERE id = :id AND schedule_revision = :revision
                        """)
                .param("id", flowId).param("revision", expectedRevision).param("next", nextRunAt)
                .update() == 1;
    }

    /** 排队：到点了但上一次还在跑，记下原定时间，下一个 tick 在运行结束后补跑一次。 */
    public boolean defer(long flowId, long expectedRevision, OffsetDateTime pendingAt, OffsetDateTime nextRunAt) {
        return jdbc.sql("""
                        UPDATE dev_flow
                           SET schedule_pending_at = :pending,
                               schedule_next_run_at = :next,
                               schedule_revision = schedule_revision + 1
                         WHERE id = :id AND schedule_revision = :revision
                        """)
                .param("id", flowId).param("revision", expectedRevision)
                .param("pending", pendingAt).param("next", nextRunAt)
                .update() == 1;
    }

    /** 抢到之后又把提交让回去了（比如手动运行刚好插进来）：退回 pending，等下一个 tick。 */
    public void requeue(long flowId, OffsetDateTime pendingAt) {
        jdbc.sql("""
                        UPDATE dev_flow
                           SET schedule_pending_at = :pending,
                               schedule_revision = schedule_revision + 1
                         WHERE id = :id AND schedule_enabled = TRUE
                        """)
                .param("id", flowId).param("pending", pendingAt).update();
    }

    /** 记一次调度失败（图非法、表达式算不出下一个点）。next 已经推进过，不会每个 tick 都刷一遍。 */
    public void recordError(long flowId, String message, OffsetDateTime at) {
        String text = message == null ? "调度失败" : message;
        jdbc.sql("""
                        UPDATE dev_flow
                           SET schedule_error = :message, schedule_error_at = :at,
                               schedule_revision = schedule_revision + 1
                         WHERE id = :id
                        """)
                .param("id", flowId).param("at", at)
                .param("message", text.length() <= 500 ? text : text.substring(0, 500))
                .update();
    }

    /** 保存调度配置；{@code enabled=false} 时保留表达式但清掉排期与排队标记。 */
    public void save(long flowId, String type, String cron, Long intervalSeconds, boolean enabled,
                     OffsetDateTime nextRunAt) {
        jdbc.sql("""
                        UPDATE dev_flow
                           SET schedule_type = :type,
                               schedule_cron = :cron,
                               schedule_interval_seconds = :interval,
                               schedule_enabled = :enabled,
                               schedule_next_run_at = :next,
                               schedule_pending_at = NULL,
                               schedule_revision = schedule_revision + 1,
                               schedule_error = NULL,
                               schedule_error_at = NULL,
                               updated_at = CURRENT_TIMESTAMP
                         WHERE id = :id
                        """)
                .param("id", flowId).param("type", type).param("cron", cron)
                .param("interval", intervalSeconds).param("enabled", enabled).param("next", nextRunAt)
                .update();
    }

    /** 清空调度：连同表达式一起抹掉，列表里回到「未配置」。 */
    public void clear(long flowId) {
        jdbc.sql("""
                        UPDATE dev_flow
                           SET schedule_type = NULL,
                               schedule_cron = NULL,
                               schedule_interval_seconds = NULL,
                               schedule_enabled = FALSE,
                               schedule_next_run_at = NULL,
                               schedule_pending_at = NULL,
                               schedule_revision = schedule_revision + 1,
                               schedule_error = NULL,
                               schedule_error_at = NULL,
                               updated_at = CURRENT_TIMESTAMP
                         WHERE id = :id
                        """)
                .param("id", flowId).update();
    }

    /** 启用中的全部调度（启动恢复时重算 next）。 */
    public List<DueFlow> enabled() {
        return jdbc.sql("""
                        SELECT id, name, schedule_type, schedule_cron, schedule_interval_seconds,
                               schedule_revision, schedule_next_run_at, schedule_pending_at
                          FROM dev_flow
                         WHERE schedule_enabled = TRUE
                         ORDER BY id
                        """)
                .query((rs, row) -> new DueFlow(rs.getLong("id"), rs.getString("name"),
                        rs.getString("schedule_type"), rs.getString("schedule_cron"),
                        nullableLong(rs, "schedule_interval_seconds"), rs.getLong("schedule_revision"),
                        rs.getObject("schedule_next_run_at", OffsetDateTime.class),
                        rs.getObject("schedule_pending_at", OffsetDateTime.class), false))
                .list();
    }

    /**
     * 启动恢复：清掉排队标记并按新算的 next 重排，返回更新条数。
     *
     * <p>停机期间错过的点直接丢弃（不补跑）——数据流按最新数据跑才有意义，
     * 补跑一串历史时点只会在启动瞬间堆出一批重复写入。
     */
    public void reschedule(long flowId, OffsetDateTime nextRunAt) {
        jdbc.sql("""
                        UPDATE dev_flow
                           SET schedule_next_run_at = :next,
                               schedule_pending_at = NULL,
                               schedule_revision = schedule_revision + 1
                         WHERE id = :id
                        """)
                .param("id", flowId).param("next", nextRunAt).update();
    }

    /** 表达式的脏数据（保存后被手工改坏）无法算出下一个点：停掉排期并留错误。 */
    public void disableBroken(long flowId, String message, OffsetDateTime at) {
        jdbc.sql("""
                        UPDATE dev_flow
                           SET schedule_next_run_at = NULL,
                               schedule_pending_at = NULL,
                               schedule_error = :message,
                               schedule_error_at = :at,
                               schedule_revision = schedule_revision + 1
                         WHERE id = :id
                        """)
                .param("id", flowId).param("at", at)
                .param("message", message == null ? "调度表达式无效" : truncate(message))
                .update();
    }

    private static String truncate(String text) {
        return text.length() <= 500 ? text : text.substring(0, 500);
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
