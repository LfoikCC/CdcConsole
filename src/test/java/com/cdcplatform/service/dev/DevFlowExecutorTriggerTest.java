package com.cdcplatform.service.dev;

import com.cdcplatform.config.DevProperties;
import com.cdcplatform.model.dev.DevFlow;
import com.cdcplatform.model.dev.DevGraph;
import com.cdcplatform.repository.ConfigRepository;
import com.cdcplatform.repository.DevFlowRepository;
import com.cdcplatform.service.dev.DevFlowExecutor.Trigger;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 执行器的触发方式落库，以及「同一条数据流同时只跑一个」的门闩。 */
class DevFlowExecutorTriggerTest {

    private final DevFlowRepository flows = mock(DevFlowRepository.class);
    private final DevGraphValidator validator = mock(DevGraphValidator.class);
    private final DevTempTableStore store = mock(DevTempTableStore.class);
    private final DevFlowExecutor executor = new DevFlowExecutor(flows, mock(ConfigRepository.class),
            validator, mock(DevNodeReader.class), mock(DevOperatorSql.class), mock(DevTargetWriter.class),
            mock(DevDatasetReader.class), store, new DevProperties(), new DevFlowChainGuard(flows));

    private DevFlow flow() {
        // 18 个字段：后面 9 个是调度，这里只需要图与版本
        return new DevFlow(1, "订单清洗", "", "DRAFT", "{}", 3, null, null, 0, "admin",
                null, null, null, null, null, null, false, null, null, 0, null, null);
    }

    private void stubSubmit() {
        when(flows.flow(1)).thenReturn(flow());
        when(flows.parseGraph("{}")).thenReturn(DevGraph.empty());
        when(validator.validate(any(), eq(true)))
                .thenReturn(new DevGraphValidator.Report(true, List.of(), List.of()));
        when(flows.hasRunningRun(1)).thenReturn(false);
        when(flows.startRun(anyLong(), anyInt(), anyString(), anyInt(), anyString(), anyString())).thenReturn(11L);
    }

    @Test
    void persistsTheTriggerTypeOnTheRun() {
        stubSubmit();

        executor.submit(1, "admin", Trigger.SCHEDULE);

        verify(flows).startRun(1, 3, "admin", 0, "{}", "SCHEDULE");
    }

    @Test
    void defaultsToManualWhenNoTriggerIsGiven() {
        stubSubmit();

        executor.submit(1, "admin");

        verify(flows).startRun(1, 3, "admin", 0, "{}", "MANUAL");
    }

    @Test
    void rejectsASecondRunOfTheSameFlowWhileTheFirstIsStillRunning() {
        stubSubmit();
        // 卡住运行线程的收尾动作，模拟「上一次还没跑完」
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            release.await(3, TimeUnit.SECONDS);
            return null;
        }).when(flows).markFlow(anyLong(), anyString(), anyLong());

        executor.submit(1, "admin", Trigger.MANUAL);

        assertThatThrownBy(() -> executor.submit(1, "admin", Trigger.MANUAL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("正在运行");

        release.countDown();
    }

    @Test
    void rejectsAChainThatReferencesItselfBeforeCreatingTheRun() {
        // 图里有一个引用自己的子任务：链守卫要在这里拦下，不能等运行到一半才无限递归
        DevGraph graph = new DevGraph(List.of(new DevGraph.DevNode("n1", DevGraphValidator.TYPE_SUB_FLOW,
                0, 0, "子任务", java.util.Map.of("flowId", 1))), List.of());
        DevFlow self = new DevFlow(1, "自引用", "", "DRAFT", "{}", 1, null, null, 0, "admin",
                null, null, null, null, null, null, false, null, null, 0, null, null);
        when(flows.flow(1)).thenReturn(self);
        when(flows.parseGraph("{}")).thenReturn(graph);
        when(validator.validate(any(), eq(true)))
                .thenReturn(new DevGraphValidator.Report(true, List.of(), List.of("n1")));

        assertThatThrownBy(() -> executor.submit(1, "admin", Trigger.MANUAL))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("循环引用");
        verify(flows, org.mockito.Mockito.never())
                .startRun(anyLong(), anyInt(), anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void allowsAnotherFlowToRunInParallel() {
        when(flows.flow(1)).thenReturn(flow());
        when(flows.flow(2)).thenReturn(new DevFlow(2, "另一条", "", "DRAFT", "{}", 1, null, null, 0, "admin",
                null, null, null, null, null, null, false, null, null, 0, null, null));
        when(flows.parseGraph("{}")).thenReturn(DevGraph.empty());
        when(validator.validate(any(), eq(true)))
                .thenReturn(new DevGraphValidator.Report(true, List.of(), List.of()));
        when(flows.hasRunningRun(anyLong())).thenReturn(false);
        AtomicReference<Long> runId = new AtomicReference<>(11L);
        when(flows.startRun(anyLong(), anyInt(), anyString(), anyInt(), anyString(), anyString()))
                .thenAnswer(invocation -> runId.getAndSet(runId.get() + 1));
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            release.await(3, TimeUnit.SECONDS);
            return null;
        }).when(flows).markFlow(anyLong(), anyString(), anyLong());

        executor.submit(1, "admin", Trigger.MANUAL);
        executor.submit(2, "admin", Trigger.MANUAL);

        // 门闩是按数据流分的，两条不同的流互不影响
        assertThat(executor.isActive(1)).isTrue();
        assertThat(executor.isActive(2)).isTrue();

        release.countDown();
    }
}
