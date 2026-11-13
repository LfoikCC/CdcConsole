package com.cdcplatform.service.dev;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 调度预设：默认值、保存回读、校验与去重。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:schedule-preset-test;DB_CLOSE_DELAY=-1",
        "cdc.cache.directory=target/test-schedule-preset-cache"
})
class SchedulePresetServiceTest {

    @Autowired
    SchedulePresetService presets;
    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void clear() {
        jdbc.sql("DELETE FROM app_setting WHERE setting_key='flow.schedule.presets'").update();
    }

    @Test
    void fallsBackToBuiltInPresetsWhenNothingWasSaved() {
        assertThat(presets.list()).extracting(SchedulePresetService.Preset::label)
                .containsExactly("每 5 分钟", "每小时", "每天 02:00", "每周一 09:00", "每月 1 日 06:00");
    }

    @Test
    void savesAndReadsBackTheList() {
        presets.save(List.of(
                new SchedulePresetService.Preset("每天 06:30", "0 30 6 * * *"),
                new SchedulePresetService.Preset("每 15 分钟", "0 */15 * * * *")));

        assertThat(presets.list()).extracting(SchedulePresetService.Preset::cron)
                .containsExactly("0 30 6 * * *", "0 */15 * * * *");
    }

    @Test
    void treatsAnEmptyListAsDeletedRatherThanFallingBack() {
        // 用户把预设全删了：不能再把默认值塞回来
        assertThat(presets.save(List.of())).isEmpty();
        assertThat(presets.list()).isEmpty();
    }

    @Test
    void dedupesByCron() {
        List<SchedulePresetService.Preset> saved = presets.save(List.of(
                new SchedulePresetService.Preset("每天 02:00", "0 0 2 * * *"),
                new SchedulePresetService.Preset("日批", "0 0 2 * * *")));

        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).label()).isEqualTo("每天 02:00");
    }

    @Test
    void rejectsInvalidCronAndBlankLabels() {
        assertThatThrownBy(() -> presets.save(List.of(
                new SchedulePresetService.Preset("写错了", "0 0 99 * * *"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cron 表达式无效");

        assertThatThrownBy(() -> presets.save(List.of(
                new SchedulePresetService.Preset(" ", "0 0 2 * * *"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能为空");
    }

    @Test
    void capsTheNumberOfPresets() {
        List<SchedulePresetService.Preset> tooMany = new ArrayList<>();
        for (int i = 0; i < SchedulePresetService.MAX_PRESETS + 1; i++) {
            tooMany.add(new SchedulePresetService.Preset("预设 " + i, "0 " + i + " * * * *"));
        }

        assertThatThrownBy(() -> presets.save(tooMany))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("最多");
    }
}
