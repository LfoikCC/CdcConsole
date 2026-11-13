package com.cdcplatform.service.dev;

import com.cdcplatform.config.CdcProperties;
import com.cdcplatform.repository.DevFlowRepository;
import com.cdcplatform.repository.DevFlowScheduleRepository;
import com.cdcplatform.repository.DevFlowScheduleRepository.DueFlow;
import com.cdcplatform.service.dev.DevFlowExecutor.Trigger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 调度循环的分支覆盖：到点空闲、到点忙（排队）、排队中继续等、排队后补跑、抢到却被手动插队。
 *
 * <p>tick 接受外部时间，测试不依赖真实时钟，也不需要等一秒。
 */
class DevFlowScheduleServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final ZoneOffset OFFSET = ZoneOffset.ofHours(8);
    /** 2026-11-12 10:00:00 +08:00 */
    private static final ZonedDateTime NOW = ZonedDateTime.of(2026, 11, 12, 10, 0, 0, 0, ZONE);

    private final DevFlowRepository flows = mock(DevFlowRepository.class);
    private final DevFlowScheduleRepository schedules = mock(DevFlowScheduleRepository.class);
    private final DevFlowExecutor executor = mock(DevFlowExecutor.class);
    private final CdcProperties props = new CdcProperties();
    private final DevFlowScheduleService service = new DevFlowScheduleService(flows, schedules, executor, props);

    private DueFlow due(long id, OffsetDateTime nextRunAt, OffsetDateTime pendingAt, boolean busy) {
        return new DueFlow(id, "数据流 " + id, "CRON", "0 */5 * * * *", null, 3, nextRunAt, pendingAt, busy);
    }

    private static OffsetDateTime at(int hour, int minute) {
        return OffsetDateTime.of(2026, 11, 12, hour, minute, 0, 0, OFFSET);
    }

    @Test
    void computesNextRunForCronAndInterval() {
        assertThat(DevFlowScheduleService.nextAfter("CRON", "0 */5 * * * *", null, NOW))
                .isEqualTo(at(10, 5));
        assertThat(DevFlowScheduleService.nextAfter("INTERVAL", null, 300L, NOW))
                .isEqualTo(at(10, 5));
        // 间隔太短、表达式非法、没写表达式都算不出下一个点
        assertThat(DevFlowScheduleService.nextAfter("INTERVAL", null, 10L, NOW)).isNull();
        assertThat(DevFlowScheduleService.nextAfter("CRON", "not a cron", null, NOW)).isNull();
        assertThat(DevFlowScheduleService.nextAfter("CRON", null, null, NOW)).isNull();
    }

    @Test
    void triggersDueFlowAndAdvancesNextRun() {
        when(executor.availablePermits()).thenReturn(2);
        when(schedules.due(any(OffsetDateTime.class), anyInt()))
                .thenReturn(List.of(due(7, at(10, 0), null, false)));
        when(schedules.claim(eq(7L), eq(3L), any(OffsetDateTime.class))).thenReturn(true);
        when(executor.submit(7, DevFlowScheduleService.SCHEDULER_ACTOR, Trigger.SCHEDULE)).thenReturn(11L);

        service.tick(NOW);

        ArgumentCaptor<OffsetDateTime> next = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(schedules).claim(eq(7L), eq(3L), next.capture());
        assertThat(next.getValue()).isEqualTo(at(10, 5));
        verify(executor).submit(7, DevFlowScheduleService.SCHEDULER_ACTOR, Trigger.SCHEDULE);
        verify(schedules, never()).defer(anyLong(), anyLong(), any(), any());
    }

    @Test
    void queuesInsteadOfRunningWhenPreviousRunStillRunning() {
        when(executor.availablePermits()).thenReturn(2);
        when(schedules.due(any(OffsetDateTime.class), anyInt()))
                .thenReturn(List.of(due(7, at(10, 0), null, true)));

        service.tick(NOW);

        // 记下原定时间排队，next 同步推进，避免每个 tick 重复排队
        verify(schedules).defer(7, 3, at(10, 0), at(10, 5));
        verify(schedules, never()).claim(anyLong(), anyLong(), any());
        verify(executor, never()).submit(anyLong(), any(), any());
    }

    @Test
    void keepsWaitingWhileQueuedAndStillRunning() {
        when(executor.availablePermits()).thenReturn(2);
        when(schedules.due(any(OffsetDateTime.class), anyInt()))
                .thenReturn(List.of(due(7, at(10, 5), at(10, 0), true)));

        service.tick(NOW);

        // 排队中且还在跑：一行都不该写，尤其不能重复触发
        verify(schedules, never()).claim(anyLong(), anyLong(), any());
        verify(schedules, never()).defer(anyLong(), anyLong(), any(), any());
        verify(executor, never()).submit(anyLong(), any(), any());
    }

    @Test
    void runsQueuedJobOncePreviousRunFinished() {
        when(executor.availablePermits()).thenReturn(2);
        when(schedules.due(any(OffsetDateTime.class), anyInt()))
                .thenReturn(List.of(due(7, at(10, 5), at(10, 0), false)));
        when(schedules.claim(eq(7L), eq(3L), any(OffsetDateTime.class))).thenReturn(true);
        when(executor.submit(7, DevFlowScheduleService.SCHEDULER_ACTOR, Trigger.SCHEDULE)).thenReturn(11L);

        service.tick(NOW);

        // 排队补跑沿用 already-advanced 的 next，不会把 10:05 这个点跳过去
        verify(schedules).claim(7, 3, at(10, 5));
        verify(executor).submit(7, DevFlowScheduleService.SCHEDULER_ACTOR, Trigger.SCHEDULE);
    }

    @Test
    void requeuesWhenManualRunWinsTheRace() {
        when(executor.availablePermits()).thenReturn(2);
        when(schedules.due(any(OffsetDateTime.class), anyInt()))
                .thenReturn(List.of(due(7, at(10, 0), null, false)));
        when(schedules.claim(eq(7L), eq(3L), any(OffsetDateTime.class))).thenReturn(true);
        when(executor.submit(7, DevFlowScheduleService.SCHEDULER_ACTOR, Trigger.SCHEDULE))
                .thenThrow(new IllegalStateException("数据流正在运行，请等待本次运行结束后再触发"));

        service.tick(NOW);

        // 抢到之后被手动运行抢先：退回排队，等它结束再补跑
        verify(schedules).requeue(7, at(10, 0));
    }

    @Test
    void recordsErrorWhenGraphIsInvalid() {
        when(executor.availablePermits()).thenReturn(2);
        when(schedules.due(any(OffsetDateTime.class), anyInt()))
                .thenReturn(List.of(due(7, at(10, 0), null, false)));
        when(schedules.claim(eq(7L), eq(3L), any(OffsetDateTime.class))).thenReturn(true);
        when(executor.submit(7, DevFlowScheduleService.SCHEDULER_ACTOR, Trigger.SCHEDULE))
                .thenThrow(new IllegalArgumentException("数据流还没有节点"));

        service.tick(NOW);

        // 图非法只记错误，next 已推进，不会每个 tick 刷一遍
        verify(schedules).recordError(eq(7L), org.mockito.ArgumentMatchers.contains("数据流还没有节点"),
                any(OffsetDateTime.class));
        verify(schedules, never()).requeue(anyLong(), any());
    }

    @Test
    void skipsWhenNoPermitIsAvailable() {
        when(executor.availablePermits()).thenReturn(0);

        service.tick(NOW);

        verifyNoInteractions(schedules);
        verify(executor, never()).submit(anyLong(), any(), any());
    }

    @Test
    void submitsAtMostAsManyAsFreePermits() {
        when(executor.availablePermits()).thenReturn(1);
        when(schedules.due(any(OffsetDateTime.class), anyInt())).thenReturn(List.of(
                due(7, at(10, 0), null, false),
                due(8, at(10, 0), null, false)));
        when(schedules.claim(anyLong(), anyLong(), any(OffsetDateTime.class))).thenReturn(true);
        when(executor.submit(7, DevFlowScheduleService.SCHEDULER_ACTOR, Trigger.SCHEDULE)).thenReturn(11L);

        service.tick(NOW);

        // 只有 1 个空闲许可就只跑 1 条，剩下的留到下一个 tick
        verify(executor).submit(7, DevFlowScheduleService.SCHEDULER_ACTOR, Trigger.SCHEDULE);
        verify(executor, never()).submit(eq(8L), any(), any());
    }

    @Test
    void recoveryCancelsResidualRunsAndReschedulesEnabledFlows() {
        when(schedules.enabled()).thenReturn(List.of(due(7, at(10, 0), at(9, 0), false)));

        service.recover();

        verify(flows).cancelResidualRuns(org.mockito.ArgumentMatchers.contains("进程重启"));
        // 停机期间错过的点不补跑：从 now 之后重算
        ArgumentCaptor<OffsetDateTime> next = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(schedules).reschedule(eq(7L), next.capture());
        assertThat(next.getValue()).isAfter(OffsetDateTime.now(ZONE).minusMinutes(1));
    }

    @Test
    void previewReturnsNextThreeTimesForValidCron() {
        var preview = service.preview("CRON", "0 */5 * * * *", null);

        assertThat(preview.valid()).isTrue();
        assertThat(preview.nextRunTimes()).hasSize(3);
        assertThat(preview.timeZone()).isEqualTo("Asia/Shanghai");
    }

    @Test
    void previewReportsInvalidExpressionInsteadOfThrowing() {
        var preview = service.preview("CRON", "0 0 99 * * *", null);

        assertThat(preview.valid()).isFalse();
        assertThat(preview.error()).contains("cron");
        assertThat(preview.nextRunTimes()).isEmpty();
    }
}
