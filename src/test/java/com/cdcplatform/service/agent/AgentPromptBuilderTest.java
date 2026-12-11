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
        var compacted = builder(20, 3000).build(history, "当前问题");
        var full = builder(20, 200000).build(history, "当前问题");
        String joined = compacted.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);
        String fullText = full.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);

        assertThat(joined).contains("已压缩");
        assertThat(joined.length()).isLessThan(fullText.length()); // 压缩后体积更小
    }

    /** 压缩摘要要保住长回答的结尾——结论通常写在最后，只留开头会丢关键信息。 */
    @Test
    void compactKeepsHeadAndTail() {
        List<Message> history = new ArrayList<>();
        // 长回答要明显大于预算，才会被压缩（否则会整条保留，测不到压缩逻辑）
        String longAnswer = "开头结论".repeat(300) + "中间内容".repeat(600) + "最终结论在这里";
        history.add(message(1, "user", "问个问题"));
        history.add(message(2, "assistant", longAnswer));
        // 再补几条短消息，让第 2 条落到「非最近轮次」从而进入压缩分支
        for (int i = 3; i <= 8; i += 1) {
            history.add(message(i, i % 2 == 0 ? "assistant" : "user", "后续" + i + "内容".repeat(50)));
        }
        var result = builder(20, 4000).build(history, "继续");
        String joined = result.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);

        assertThat(joined).contains("已压缩");
        assertThat(joined).contains("中间省略");      // 明确标出被省略的部分
        assertThat(joined).contains("最终结论在这里"); // 结尾结论必须保住
    }

    /**
     * 大窗口模型（如 hy4flash-free 的 960k 档）应该保留大预算，不能硬压成小模型的口径。
     * 按 1 token≈2 字符，960k 对应百万级字符预算，几万字的历史应当原样保留。
     */
    @Test
    void largeConfiguredWindowKeepsHistory() {
        List<Message> history = new ArrayList<>();
        history.add(message(1, "user", "设计一版前端"));
        history.add(message(2, "assistant", "长回答".repeat(5000)));   // 约 1.5 万字
        history.add(message(3, "user", "再改一下"));
        history.add(message(4, "assistant", "补充".repeat(3000)));

        var result = builder(20, 24000).build(history, "继续", null, null, null, null, "960k");
        String joined = result.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);

        // 960k 档下几万字历史完全放得下，不该被压成摘要
        assertThat(joined).doesNotContain("已压缩");
        assertThat(joined).contains("长回答");
    }

    /** 但配置写得离谱大（如多打几个 0）时仍要有绝对上限，避免请求体撑爆。 */
    @Test
    void absurdlyLargeWindowIsClamped() {
        List<Message> history = new ArrayList<>();
        for (int i = 0; i < 200; i += 1) {
            history.add(message(i + 1, "user", "历史".repeat(5000)));   // 每条 1 万字
        }
        var result = builder(500, 24000).build(history, "继续", null, null, null, null, "99999m");
        String joined = result.stream().map(row -> String.valueOf(row.get("content")))
                .reduce("", String::concat);

        assertThat(joined.length()).isLessThan(1_100_000);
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
