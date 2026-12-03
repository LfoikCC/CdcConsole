package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Message;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentPromptBuilderTest {

    private AgentPromptBuilder builder(int maxMessages, int maxChars) {
        AgentProperties properties = new AgentProperties();
        properties.setMaxContextMessages(maxMessages);
        properties.setMaxContextChars(maxChars);
        return new AgentPromptBuilder(properties);
    }

    private static Message message(long id, String role, String content) {
        return new Message(id, 1, role, content, "DONE", null, null, null, null, null,
                OffsetDateTime.now(), OffsetDateTime.now(), null, null, null);
    }

    @Test
    void keepsSystemAndLatestUserWhenTrimming() {
        List<Message> history = new ArrayList<>();
        for (int i = 0; i < 10; i += 1) history.add(message(i + 1, i % 2 == 0 ? "user" : "assistant", "历史" + i));

        var result = builder(4, 2000).build(history, "当前问题");

        assertThat(result).hasSizeLessThanOrEqualTo(5); // system + 最多 3 条历史 + 当前输入
        assertThat(result.get(0).get("role")).isEqualTo("system");
        Map<String, Object> last = result.get(result.size() - 1);
        assertThat(last).containsEntry("role", "user").containsEntry("content", "当前问题");
        // 从最老的丢：保留的一定是最后几条
        assertThat(result.stream().anyMatch(row -> "历史9".equals(row.get("content")))).isTrue();
        assertThat(result.stream().anyMatch(row -> "历史0".equals(row.get("content")))).isFalse();
    }

    @Test
    void dropsUnfinishedMessagesAndRejectsBlankInput() {
        List<Message> history = List.of(
                message(1, "user", "已完成"),
                new Message(2, 1, "assistant", "", "STREAMING", null, null, null, null, null,
                        OffsetDateTime.now(), null, null, null, null));
        var result = builder(20, 24000).build(history, "继续");
        assertThat(result).hasSize(3); // system + 1 条完成的历史 + 当前输入
        assertThatThrownBy(() -> builder(20, 24000).build(history, "  "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------- 搜索上下文 ----------

    private static com.cdcplatform.model.agent.AgentModels.SearchResult source(String title, String content) {
        return new com.cdcplatform.model.agent.AgentModels.SearchResult(
                title, "https://example.com/" + title, "摘要" + title, "example.com", "", content);
    }

    @Test
    void injectsSourcesWithIndexUrlAndContent() {
        var sources = List.of(source("甲", "甲的正文"), source("乙", null));
        var result = builder(20, 24000).build(List.of(), "问题", sources, null,
                com.cdcplatform.model.agent.AgentModels.SearchStatus.OK, null);

        String searchBlock = String.valueOf(result.get(1).get("content"));
        assertThat(result.get(1).get("role")).isEqualTo("system");
        assertThat(searchBlock).contains("[1] 甲").contains("链接：https://example.com/甲").contains("摘要：摘要甲");
        assertThat(searchBlock).contains("正文：甲的正文");
        assertThat(searchBlock).contains("[2] 乙");
        // 第二条没有正文，就不该出现空的「正文：」
        assertThat(searchBlock.split("正文：", -1)).hasSize(2);
    }

    @Test
    void tellsModelWhenSearchFailed() {
        var result = builder(20, 24000).build(List.of(), "问题", null, null,
                com.cdcplatform.model.agent.AgentModels.SearchStatus.FAILED, "bing: HTTP 503");
        String block = String.valueOf(result.get(1).get("content"));
        assertThat(block).contains("联网搜索失败").contains("bing: HTTP 503").contains("禁止编造");
        assertThat(block).doesNotContain("以下是联网搜索到的资料");
    }

    @Test
    void tellsModelWhenSearchEmpty() {
        var result = builder(20, 24000).build(List.of(), "问题", null, null,
                com.cdcplatform.model.agent.AgentModels.SearchStatus.EMPTY, null);
        assertThat(String.valueOf(result.get(1).get("content")))
                .contains("没有找到相关网页").contains("不要编造");
    }

    @Test
    void addsNothingWhenStatusNull() {
        var result = builder(20, 24000).build(List.of(), "问题", null, null, null, null);
        assertThat(result).hasSize(2); // system + 当前输入，没有额外搜索块
    }

    @Test
    void capsPromptSourcesAndClips() {
        AgentProperties properties = new AgentProperties();
        properties.getSearch().setPromptSources(2);
        properties.getSearch().setPromptChars(1000);
        var builder = new AgentPromptBuilder(properties);
        var sources = List.of(source("一", null), source("二", null), source("三", null));

        String block = String.valueOf(builder.build(List.of(), "问题", sources, null,
                com.cdcplatform.model.agent.AgentModels.SearchStatus.OK, null).get(1).get("content"));

        assertThat(block).contains("[1] 一").contains("[2] 二");
        assertThat(block).doesNotContain("[3] 三");
        assertThat(block).contains("另有 1 条结果未列出");
    }

    /** 超预算时早期消息压成摘要，而不是整条丢掉；最近几轮保持完整。 */
    @Test
    void compactsOlderHistoryInsteadOfDropping() {
        List<Message> history = new ArrayList<>();
        for (int i = 0; i < 8; i += 1) {
            history.add(message(i + 1, i % 2 == 0 ? "user" : "assistant", "历史" + i + "内容".repeat(300)));
        }
        var compacted = builder(20, 500).build(history, "当前问题");
        var full = builder(20, 200000).build(history, "当前问题");
        String joined = compacted.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);
        String fullText = full.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);

        assertThat(joined).contains("已压缩");
        assertThat(joined).contains("历史7");     // 最近一轮完整保留
        assertThat(joined.length()).isLessThan(fullText.length()); // 压缩后体积更小
    }

    /** 模型各自的上下文窗口决定压缩力度。 */
    @Test
    void contextWindowChangesBudget() {
        List<Message> history = new ArrayList<>();
        for (int i = 0; i < 20; i += 1) {
            history.add(message(i + 1, "user", "历史" + i + "内容".repeat(300)));
        }
        var small = builder(30, 20000).build(history, "当前", null, null, null, null, "8k");
        var large = builder(30, 20000).build(history, "当前", null, null, null, null, "200k");

        String smallText = small.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);
        String largeText = large.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);

        assertThat(smallText).contains("已压缩");
        assertThat(largeText).doesNotContain("已压缩");
        assertThat(largeText).contains("历史0内容");
    }

    @Test
    void autoAndBlankContextWindowFallBackToDefault() {
        List<Message> history = List.of(message(1, "user", "历史"));
        var auto = builder(20, 20000).build(history, "当前", null, null, null, null, "auto");
        var blank = builder(20, 20000).build(history, "当前", null, null, null, null, "");
        assertThat(auto).isEqualTo(blank);
    }
}
