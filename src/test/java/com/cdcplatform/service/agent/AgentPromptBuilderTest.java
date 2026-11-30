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
}
