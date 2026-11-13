package com.cdcplatform.service.dev;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 调度弹窗里的「常用预设」。
 *
 * <p>存在 {@code app_setting} 里而不是写死在前端：预设是团队共享的约定（比如「每天 02:00」对应
 * 公司口径的日批），一个人加完别人应该也能看到。没有记录时返回内置的 5 条默认预设，
 * 存过空数组就表示用户把预设全删了，不再回填。
 */
@Service
public class SchedulePresetService {

    /** 预设条数上限：再多下拉就没法用了，也防止有人拿这个当配置库。 */
    static final int MAX_PRESETS = 20;
    private static final String KEY = "flow.schedule.presets";

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public SchedulePresetService(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** 一条预设：显示名 + 6 段 cron（秒 分 时 日 月 周）。 */
    public record Preset(String label, String cron) {
    }

    private static final List<Preset> DEFAULTS = List.of(
            new Preset("每 5 分钟", "0 */5 * * * *"),
            new Preset("每小时", "0 0 * * * *"),
            new Preset("每天 02:00", "0 0 2 * * *"),
            new Preset("每周一 09:00", "0 0 9 * * MON"),
            new Preset("每月 1 日 06:00", "0 0 6 1 * *"));

    public List<Preset> list() {
        String raw = jdbc.sql("SELECT setting_value FROM app_setting WHERE setting_key=:key")
                .param("key", KEY).query(String.class).optional().orElse(null);
        if (raw == null || raw.isBlank()) {
            return DEFAULTS;
        }
        try {
            List<Preset> stored = json.readValue(raw, new TypeReference<List<Preset>>() {
            });
            return stored == null ? List.of() : stored;
        } catch (Exception e) {
            // 存进去的内容被外部改坏了：退回默认值，别让整个弹窗打不开
            return DEFAULTS;
        }
    }

    /** 全量替换预设；返回清洗后的结果（去掉空项与重复 cron）。 */
    public List<Preset> save(List<Preset> presets) {
        List<Preset> input = presets == null ? List.of() : presets;
        if (input.size() > MAX_PRESETS) {
            throw new IllegalArgumentException("预设最多 " + MAX_PRESETS + " 条");
        }
        List<Preset> cleaned = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Preset preset : input) {
            if (preset == null) {
                continue;
            }
            String label = preset.label() == null ? "" : preset.label().trim();
            String cron = preset.cron() == null ? "" : preset.cron().trim();
            if (label.isEmpty() || cron.isEmpty()) {
                throw new IllegalArgumentException("预设的名称和 cron 表达式都不能为空");
            }
            if (label.length() > 40) {
                throw new IllegalArgumentException("预设名称不能超过 40 个字符：" + label);
            }
            if (cron.length() > 120) {
                throw new IllegalArgumentException("cron 表达式不能超过 120 个字符");
            }
            try {
                if (CronExpression.parse(cron).next(java.time.ZonedDateTime.now()) == null) {
                    throw new IllegalArgumentException("预设「" + label + "」的表达式算不出下一个执行时间");
                }
            } catch (IllegalArgumentException e) {
                if (e.getMessage() != null && e.getMessage().startsWith("预设")) {
                    throw e;
                }
                throw new IllegalArgumentException("预设「" + label + "」的 cron 表达式无效：" + e.getMessage(), e);
            }
            // 同一个表达式存两条没有意义，下拉里会分不清
            if (!seen.add(cron)) {
                continue;
            }
            cleaned.add(new Preset(label, cron));
        }
        String value;
        try {
            value = json.writeValueAsString(cleaned);
        } catch (Exception e) {
            throw new IllegalArgumentException("预设保存失败：无法序列化", e);
        }
        int changed = jdbc.sql("UPDATE app_setting SET setting_value=:value,updated_at=CURRENT_TIMESTAMP "
                        + "WHERE setting_key=:key")
                .param("key", KEY).param("value", value).update();
        if (changed == 0) {
            jdbc.sql("INSERT INTO app_setting(setting_key,setting_value) VALUES(:key,:value)")
                    .param("key", KEY).param("value", value).update();
        }
        return cleaned;
    }
}
