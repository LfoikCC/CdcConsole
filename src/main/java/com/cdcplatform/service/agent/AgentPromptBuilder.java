package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Message;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把会话历史裁成 OpenAI 兼容的 messages 数组。
 *
 * <p>没有上下文裁剪的话，一个长会话迟早把请求体撑到网关报错；裁剪时必须从最老的丢，
 * 且保证 system 与最后一条 user 一定在。
 */
@Component
public class AgentPromptBuilder {
    /** 单条输入上限：再长通常是误粘贴整张表，直接拒绝比让网关报 400 更清楚。 */
    private static final int MAX_SINGLE_CHARS = 32000;
    private static final String SYSTEM = """
            你是数据平台 Fluxa 的智能助手，回答简洁、直接、可执行。
            给出代码时必须使用带语言标记的三反引号围栏，例如 ```sql、```html、```js。
            HTML / CSS / JavaScript 代码会被放进沙箱预览，请给出可直接运行的完整片段。
            不要输出伪造的执行结果；不确定就说不确定。
            """;

    private final AgentProperties properties;

    public AgentPromptBuilder(AgentProperties properties) {
        this.properties = properties;
    }

    public List<Map<String, Object>> build(List<Message> history, String userContent) {
        if (userContent == null || userContent.isBlank()) throw new IllegalArgumentException("消息内容不能为空");
        if (userContent.length() > MAX_SINGLE_CHARS) throw new IllegalArgumentException("单条消息不能超过 32000 字");

        List<Map<String, Object>> result = new ArrayList<>();
        result.add(message("system", SYSTEM));

        List<Message> usable = (history == null ? List.<Message>of() : history).stream()
                .filter(item -> "DONE".equals(item.status()) && item.content() != null && !item.content().isBlank())
                .toList();
        int maxMessages = Math.max(2, properties.getMaxContextMessages());
        int from = Math.max(0, usable.size() - (maxMessages - 1));
        List<Message> kept = new ArrayList<>(usable.subList(from, usable.size()));
        kept.add(null); // 占位，最后追加本次输入

        int budget = Math.max(2000, properties.getMaxContextChars());
        while (!kept.isEmpty()) {
            int chars = kept.stream().mapToInt(item -> item == null ? userContent.length() : item.content().length()).sum();
            if (chars <= budget || kept.size() == 1) break;
            // 从最早的对话开始丢，列表末尾的 null（当前输入）永远保留
            kept.remove(0);
        }
        for (Message item : kept) {
            if (item == null) result.add(message("user", userContent));
            else result.add(message(item.role(), item.content()));
        }
        return result;
    }

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("role", role);
        row.put("content", content);
        return row;
    }
}
