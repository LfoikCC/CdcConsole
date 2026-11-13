package com.cdcplatform.service.dev;

import com.cdcplatform.config.CdcProperties;
import com.cdcplatform.model.dev.DevFlow;
import com.cdcplatform.repository.DevFlowRepository;
import com.cdcplatform.repository.DevFlowScheduleRepository;
import com.cdcplatform.repository.DevFlowScheduleRepository.DueFlow;
import com.cdcplatform.service.dev.DevFlowExecutor.Trigger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 数据流调度：支持「定时（cron）」与「固定间隔」两种方式，可启停。
 *
 * <p>三个口径（与产品确认过）：
 * <ul>
 *   <li><b>到点但上次没跑完 → 排队</b>：记 {@code schedule_pending_at}，等这次运行结束后补跑一次，
 *       队列深度 1。不并行是因为每次运行都会清自己的临时表，并行只会互相干扰。</li>
 *   <li><b>停机期间错过的点 → 不补跑</b>：启动时从 {@code now} 重算下一次，历史点直接丢弃。</li>
 *   <li><b>多实例 → revision 条件更新</b>：抢到的那一个才会提交运行，抢不到的最多晚一个周期。</li>
 * </ul>
 *
 * <p>tick 用 {@code fixedDelay} 而不是 cron：固定延迟不会在上一次没跑完时叠加执行，
 * 而这里每秒只做一条带索引的查询，开销可以忽略。
 */
@Service
public class DevFlowScheduleService {

    private static final Logger log = LoggerFactory.getLogger(DevFlowScheduleService.class);

    /** 间隔下限：1 分钟以下会把运行记录刷成噪音，也会把 H2 写满。 */
    static final long MIN_INTERVAL_SECONDS = 60;
    /** 间隔上限：30 天。再长基本等于「手动跑」，没有调度意义。 */
    static final long MAX_INTERVAL_SECONDS = 30L * 24 * 60 * 60;

    /** 调度触发时写进运行记录的操作人；真实触发来源看 {@code trigger_type}。 */
    static final String SCHEDULER_ACTOR = "scheduler";

    private final DevFlowRepository flows;
    private final DevFlowScheduleRepository schedules;
    private final DevFlowExecutor executor;
    private final CdcProperties props;

    public DevFlowScheduleService(DevFlowRepository flows, DevFlowScheduleRepository schedules,
                                  DevFlowExecutor executor, CdcProperties props) {
        this.flows = flows;
        this.schedules = schedules;
        this.executor = executor;
        this.props = props;
    }

    // ------------------------------------------------------------- 查询视图

    /** 保存/查询返回给前端的调度视图。 */
    public record ScheduleView(Long flowId, boolean enabled, String type, String cron, Long intervalSeconds,
                               OffsetDateTime nextRunAt, OffsetDateTime pendingAt, String error,
                               String timeZone) {
    }

    /** cron 预览：非法不抛异常，直接把原因回给弹窗内联展示。 */
    public record SchedulePreview(boolean valid, List<OffsetDateTime> nextRunTimes, String timeZone, String error) {
    }

    public ScheduleView view(long flowId) {
        return view(flows.flow(flowId));
    }

    public ScheduleView view(DevFlow flow) {
        return new ScheduleView(flow.id(), flow.scheduleEnabled(), flow.scheduleType(),
                flow.scheduleCron(), flow.scheduleIntervalSeconds(), flow.scheduleNextRunAt(),
                flow.schedulePendingAt(), flow.scheduleError(), zone().getId());
    }

    // ---------------------------------------------------------------- 写入

    /**
     * 保存调度配置。
     *
     * @param enabled  null 视为 true（弹窗里默认就是开的）
     * @param type     CRON / INTERVAL
     * @param cron     6 段表达式（秒 分 时 日 月 周）
     * @param interval 固定间隔的秒数
     */
    public ScheduleView save(long flowId, Boolean enabled, String type, String cron, Long intervalSeconds) {
        flows.flow(flowId);
        boolean on = enabled == null || enabled;
        String kind = type == null || type.isBlank() ? null : type.trim().toUpperCase(Locale.ROOT);
        if (!on && kind == null) {
            // 停用且没给方式：等同于清空，避免留下半截配置
            schedules.clear(flowId);
            return view(flowId);
        }
        validate(kind, cron, intervalSeconds);
        String expression = "CRON".equals(kind) ? cron.trim() : null;
        Long interval = "INTERVAL".equals(kind) ? intervalSeconds : null;
        OffsetDateTime next = on ? nextAfter(kind, expression, interval, now()) : null;
        schedules.save(flowId, kind, expression, interval, on, next);
        return view(flowId);
    }

    public void clear(long flowId) {
        flows.flow(flowId);
        schedules.clear(flowId);
    }

    /** 校验并给出接下来 3 次时间；非法表达式不抛异常，弹窗里内联展示。 */
    public SchedulePreview preview(String type, String cron, Long intervalSeconds) {
        String kind = type == null ? null : type.trim().toUpperCase(Locale.ROOT);
        try {
            validate(kind, cron, intervalSeconds);
        } catch (IllegalArgumentException e) {
            return new SchedulePreview(false, List.of(), zone().getId(), e.getMessage());
        }
        List<OffsetDateTime> times = new ArrayList<>();
        ZonedDateTime cursor = now();
        for (int i = 0; i < 3; i++) {
            OffsetDateTime next = nextAfter(kind, cron == null ? null : cron.trim(), intervalSeconds, cursor);
            if (next == null) {
                break;
            }
            times.add(next);
            cursor = next.atZoneSameInstant(zone());
        }
        return new SchedulePreview(true, times, zone().getId(), null);
    }

    // -------------------------------------------------------------- 调度循环

    @Scheduled(fixedDelay = 1000)
    void tick() {
        try {
            tick(now());
        } catch (Exception e) {
            // 调度线程抛异常会被 Spring 吞掉但会停掉后续执行（固定延迟不会），这里显式兜住并留日志
            log.warn("数据流调度扫描失败：{}", e.getMessage(), e);
        }
    }

    /**
     * 一轮扫描。包可见，测试直接喂固定时间，不依赖真实时钟。
     *
     * <p>每轮最多提交「空闲许可数」条：超出的留到下一个 tick，否则一次造出一堆卡在信号量上的
     * RUNNING 记录，界面上会显示一堆「运行中」但其实还没开始。
     */
    void tick(ZonedDateTime now) {
        int budget = executor.availablePermits();
        if (budget <= 0) {
            return;
        }
        OffsetDateTime at = now.toOffsetDateTime();
        List<DueFlow> due = schedules.due(at, Math.max(budget * 4, 8));
        int submitted = 0;
        for (DueFlow item : due) {
            if (submitted >= budget) {
                break;
            }
            try {
                if (item.pendingAt() != null) {
                    // 排队中：还在跑就继续等，绝不重复触发
                    if (item.busy()) {
                        continue;
                    }
                    // 上一次已结束：补跑一次，next 在排队时已经推进过，这里保持不动
                    OffsetDateTime next = item.nextRunAt() != null
                            ? item.nextRunAt()
                            : nextAfter(item.scheduleType(), item.scheduleCron(), item.scheduleIntervalSeconds(), now);
                    if (!schedules.claim(item.id(), item.revision(), next)) {
                        continue;
                    }
                    submitted += submit(item.id(), item.pendingAt());
                    continue;
                }
                if (item.busy()) {
                    // 到点了但上一次还在跑：记下原定时间排队，下次运行结束后补跑一次
                    OffsetDateTime next = nextAfter(item.scheduleType(), item.scheduleCron(),
                            item.scheduleIntervalSeconds(), now);
                    if (next == null) {
                        schedules.disableBroken(item.id(), "调度表达式算不出下一个执行时间", at);
                        continue;
                    }
                    schedules.defer(item.id(), item.revision(), item.nextRunAt(), next);
                    continue;
                }
                OffsetDateTime dueAt = item.nextRunAt();
                OffsetDateTime next = nextAfter(item.scheduleType(), item.scheduleCron(),
                        item.scheduleIntervalSeconds(), now);
                if (next == null) {
                    schedules.disableBroken(item.id(), "调度表达式算不出下一个执行时间", at);
                    continue;
                }
                if (!schedules.claim(item.id(), item.revision(), next)) {
                    continue;
                }
                submitted += submit(item.id(), dueAt);
            } catch (RuntimeException e) {
                // 单条出错不能影响同一轮里其它数据流
                log.warn("数据流 {} 的调度处理失败：{}", item.id(), e.getMessage());
            }
        }
    }

    /** @return 实际提交了几条（0 或 1），用来扣预算 */
    private int submit(long flowId, OffsetDateTime fallbackPendingAt) {
        try {
            executor.submit(flowId, SCHEDULER_ACTOR, Trigger.SCHEDULE);
            return 1;
        } catch (IllegalStateException e) {
            // 抢到之后手动运行先启动了：退回排队，等它结束再补跑
            schedules.requeue(flowId, fallbackPendingAt);
            return 0;
        } catch (IllegalArgumentException e) {
            // 图非法：next 已经推进，只记错误，不会每个 tick 刷一遍；修好后下一个点自动恢复
            schedules.recordError(flowId, "数据流校验未通过：" + e.getMessage(), now().toOffsetDateTime());
            log.warn("数据流 {} 的调度触发被跳过：{}", flowId, e.getMessage());
            return 0;
        }
    }

    // -------------------------------------------------------------- 启动恢复

    /**
     * 启动恢复：残留 RUNNING 落 CANCELED、启用中的调度从 now 重算下一次。
     *
     * <p>残留 RUNNING 必须清掉，否则串行化的 RUNNING 预检会让这条数据流再也跑不起来
     * （以前只能手动点取消才能恢复）。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        try {
            int canceled = flows.cancelResidualRuns("进程重启，未完成的运行已终止");
            if (canceled > 0) {
                log.info("启动时终止了 {} 条上次进程遗留的运行", canceled);
            }
        } catch (Exception e) {
            log.warn("启动时终止遗留运行失败：{}", e.getMessage());
        }
        ZonedDateTime now = now();
        OffsetDateTime at = now.toOffsetDateTime();
        for (DueFlow flow : schedules.enabled()) {
            try {
                OffsetDateTime next = nextAfter(flow.scheduleType(), flow.scheduleCron(),
                        flow.scheduleIntervalSeconds(), now);
                if (next == null) {
                    schedules.disableBroken(flow.id(), "调度表达式无效：" + flow.scheduleCron(), at);
                } else {
                    schedules.reschedule(flow.id(), next);
                }
            } catch (Exception e) {
                log.warn("重算数据流 {} 的调度失败：{}", flow.id(), e.getMessage());
            }
        }
    }

    // -------------------------------------------------------------- 时间计算

    /**
     * 严格 after {@code now} 的下一个执行时间；表达式非法或无未来点时返回 null。
     *
     * <p>{@link CronExpression#next} 本身就是「之后的第一个点」，所以天然不会补跑历史点。
     */
    static OffsetDateTime nextAfter(String type, String cron, Long intervalSeconds, ZonedDateTime now) {
        String kind = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        if ("INTERVAL".equals(kind)) {
            if (intervalSeconds == null || intervalSeconds < MIN_INTERVAL_SECONDS) {
                return null;
            }
            return now.plusSeconds(intervalSeconds).toOffsetDateTime();
        }
        if ("CRON".equals(kind)) {
            if (cron == null || cron.isBlank()) {
                return null;
            }
            try {
                ZonedDateTime next = CronExpression.parse(cron.trim()).next(now);
                return next == null ? null : next.toOffsetDateTime();
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return null;
    }

    /** 校验表达式；非法时抛 {@link IllegalArgumentException}（→ 400）。 */
    private void validate(String type, String cron, Long intervalSeconds) {
        if ("CRON".equals(type)) {
            if (cron == null || cron.isBlank()) {
                throw new IllegalArgumentException("请填写 cron 表达式");
            }
            String expression = cron.trim();
            if (expression.length() > 120) {
                throw new IllegalArgumentException("cron 表达式不能超过 120 个字符");
            }
            CronExpression parsed;
            try {
                parsed = CronExpression.parse(expression);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("cron 表达式无效：" + e.getMessage(), e);
            }
            if (parsed.next(now()) == null) {
                throw new IllegalArgumentException("cron 表达式算不出下一个执行时间");
            }
            return;
        }
        if ("INTERVAL".equals(type)) {
            if (intervalSeconds == null) {
                throw new IllegalArgumentException("请填写间隔时长");
            }
            if (intervalSeconds < MIN_INTERVAL_SECONDS) {
                throw new IllegalArgumentException("间隔不能小于 1 分钟");
            }
            if (intervalSeconds > MAX_INTERVAL_SECONDS) {
                throw new IllegalArgumentException("间隔不能超过 30 天");
            }
            return;
        }
        throw new IllegalArgumentException("请选择调度方式：定时或固定间隔");
    }

    private ZonedDateTime now() {
        return ZonedDateTime.now(zone());
    }

    private ZoneId zone() {
        try {
            return ZoneId.of(props.getTimeZone());
        } catch (Exception e) {
            return ZoneId.systemDefault();
        }
    }
}
