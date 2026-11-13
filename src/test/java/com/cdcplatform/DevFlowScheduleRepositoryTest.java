package com.cdcplatform;

import com.cdcplatform.model.dev.DevGraph;
import com.cdcplatform.repository.DevFlowRepository;
import com.cdcplatform.repository.DevFlowScheduleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 调度仓储：到期筛选、revision 条件更新、保存/清空、启动时终止残留运行。
 *
 * <p>这些是「不会被重复触发」和「重启后能自愈」的地基，必须对着真库跑一遍。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:flow-schedule-test;DB_CLOSE_DELAY=-1",
        "cdc.cache.directory=target/test-flow-schedule-cache"
})
class DevFlowScheduleRepositoryTest {

    private static final ZoneOffset OFFSET = ZoneOffset.ofHours(8);
    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 11, 12, 10, 0, 0, 0, OFFSET);

    @Autowired
    DevFlowRepository flows;
    @Autowired
    DevFlowScheduleRepository schedules;

    private long flow(String name) {
        return flows.create(name, "", DevGraph.empty(), "admin");
    }

    @Test
    void returnsOnlyEnabledAndDueFlows() {
        long dueNow = flow("到点了");
        long later = flow("还没到");
        long disabled = flow("停用的");

        schedules.save(dueNow, "CRON", "0 */5 * * * *", null, true, NOW.minusMinutes(1));
        schedules.save(later, "CRON", "0 */5 * * * *", null, true, NOW.plusHours(1));
        schedules.save(disabled, "CRON", "0 */5 * * * *", null, false, null);

        List<DevFlowScheduleRepository.DueFlow> items = schedules.due(NOW, 10);

        assertThat(items).extracting(DevFlowScheduleRepository.DueFlow::id).contains(dueNow);
        assertThat(items).extracting(DevFlowScheduleRepository.DueFlow::id).doesNotContain(later, disabled);
    }

    @Test
    void marksBusyWhenFlowHasRunningRun() {
        long id = flow("在跑的");
        schedules.save(id, "CRON", "0 */5 * * * *", null, true, NOW.minusMinutes(1));
        long runId = flows.startRun(id, 1, "admin", 1, "{}");

        assertThat(schedules.due(NOW, 10)).filteredOn(item -> item.id() == id)
                .singleElement().satisfies(item -> assertThat(item.busy()).isTrue());

        flows.finishRun(runId, "SUCCEEDED", 0, null, 1, 10);
        assertThat(schedules.due(NOW, 10)).filteredOn(item -> item.id() == id)
                .singleElement().satisfies(item -> assertThat(item.busy()).isFalse());
    }

    @Test
    void claimOnlySucceedsOnceForTheSameRevision() {
        long id = flow("抢一次");
        schedules.save(id, "CRON", "0 */5 * * * *", null, true, NOW.minusMinutes(1));

        long revision = schedules.due(NOW, 10).stream().filter(item -> item.id() == id).findFirst()
                .orElseThrow().revision();

        assertThat(schedules.claim(id, revision, NOW.plusMinutes(5))).isTrue();
        // 第二个实例拿着同一个 revision 再抢：必须失败，否则会跑两遍
        assertThat(schedules.claim(id, revision, NOW.plusMinutes(5))).isFalse();
        assertThat(flows.flow(id).scheduleNextRunAt()).isEqualTo(NOW.plusMinutes(5));
    }

    @Test
    void deferSetsPendingAndAdvancesNext() {
        long id = flow("排队");
        schedules.save(id, "CRON", "0 */5 * * * *", null, true, NOW.minusMinutes(1));
        long revision = schedules.due(NOW, 10).stream().filter(item -> item.id() == id).findFirst()
                .orElseThrow().revision();

        assertThat(schedules.defer(id, revision, NOW, NOW.plusMinutes(5))).isTrue();

        var flow = flows.flow(id);
        assertThat(flow.schedulePendingAt()).isEqualTo(NOW);
        assertThat(flow.scheduleNextRunAt()).isEqualTo(NOW.plusMinutes(5));
        // 排队中的也算到期候选，否则永远补不上
        assertThat(schedules.due(NOW.plusMinutes(1), 10))
                .extracting(DevFlowScheduleRepository.DueFlow::id).contains(id);
    }

    @Test
    void saveKeepsExpressionWhenDisabledAndClearRemovesIt() {
        long id = flow("启停");

        schedules.save(id, "INTERVAL", null, 300L, true, NOW.plusMinutes(5));
        assertThat(flows.flow(id).scheduleIntervalSeconds()).isEqualTo(300L);

        // 停用保留表达式，只是不再排期
        schedules.save(id, "INTERVAL", null, 300L, false, null);
        var disabled = flows.flow(id);
        assertThat(disabled.scheduleEnabled()).isFalse();
        assertThat(disabled.scheduleIntervalSeconds()).isEqualTo(300L);
        assertThat(disabled.scheduleNextRunAt()).isNull();

        schedules.clear(id);
        var cleared = flows.flow(id);
        assertThat(cleared.scheduleType()).isNull();
        assertThat(cleared.scheduleIntervalSeconds()).isNull();
        assertThat(cleared.scheduleEnabled()).isFalse();
    }

    @Test
    void cancelResidualRunsHealsAfterRestart() {
        long id = flow("残留运行");
        long runId = flows.startRun(id, 1, "admin", 1, "{}");
        assertThat(flows.hasRunningRun(id)).isTrue();

        int canceled = flows.cancelResidualRuns("进程重启，未完成的运行已终止");

        assertThat(canceled).isGreaterThanOrEqualTo(1);
        assertThat(flows.hasRunningRun(id)).isFalse();
        assertThat(flows.flow(id).lastRunStatus()).isEqualTo("CANCELED");
        assertThat(flows.run(id, runId).message()).contains("进程重启");
    }
}
