package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** CLI 通道的纯逻辑：上下文拼装、增量解析、错误翻译。不启动真实进程。 */
class CodeBuddyCliClientTest {

    private final ObjectMapper json = new ObjectMapper();
    private final CodeBuddyCliClient client = new CodeBuddyCliClient(
            json, new AgentProperties(), new AgentMcpContextStore(), 8080);

    private static Map<String, Object> msg(String role, String content) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("role", role);
        row.put("content", content);
        return row;
    }

    @Test
    void joinsSystemMessagesIntoOnePrompt() {
        List<Map<String, Object>> messages = List.of(
                msg("system", "你是数据平台助手"),
                msg("system", "以下是联网搜索到的资料"),
                msg("user", "问题"));

        assertThat(CodeBuddyCliClient.joinSystem(messages))
                .isEqualTo("你是数据平台助手\n\n以下是联网搜索到的资料");
    }

    @Test
    void buildsConversationWithHistoryAndCurrentQuestion() {
        List<Map<String, Object>> messages = List.of(
                msg("system", "人设"),
                msg("user", "第一个问题"),
                msg("assistant", "第一个回答"),
                msg("user", "第二个问题"));

        String prompt = CodeBuddyCliClient.joinConversation(messages);

        assertThat(prompt).contains("用户：第一个问题").contains("助手：第一个回答");
        assertThat(prompt).contains("当前问题：\n第二个问题");
        assertThat(prompt).doesNotContain("人设");
    }

    @Test
    void singleTurnUsesQuestionDirectly() {
        String prompt = CodeBuddyCliClient.joinConversation(List.of(msg("user", "就一个问题")));
        assertThat(prompt).isEqualTo("就一个问题");
    }

    @Test
    void ignoresImagePartsAndKeepsText() {
        Map<String, Object> image = Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,xx"));
        Map<String, Object> text = Map.of("type", "text", "text", "看看这张图");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("role", "user");
        row.put("content", List.of(text, image));

        assertThat(CodeBuddyCliClient.flattenParts(row.get("content"))).isEqualTo("看看这张图");
    }

    @Test
    void routesTextAndThinkingDeltas() {
        List<String> deltas = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();

        client.readStreamEvent(json.valueToTree(Map.of(
                        "type", "content_block_delta",
                        "delta", Map.of("type", "text_delta", "text", "正文"))),
                content, reasoning, deltas::add, reasons::add);
        client.readStreamEvent(json.valueToTree(Map.of(
                        "type", "content_block_delta",
                        "delta", Map.of("type", "thinking_delta", "thinking", "思考"))),
                content, reasoning, deltas::add, reasons::add);

        assertThat(deltas).containsExactly("正文");
        assertThat(reasons).containsExactly("思考");
        assertThat(content.toString()).isEqualTo("正文");
        assertThat(reasoning.toString()).isEqualTo("思考");
    }

    @Test
    void ignoresNonDeltaEvents() {
        List<String> deltas = new ArrayList<>();
        client.readStreamEvent(json.valueToTree(Map.of("type", "message_start")),
                new StringBuilder(), new StringBuilder(), deltas::add, text -> { });
        assertThat(deltas).isEmpty();
    }

    @Test
    void timeoutWithOutputCountsAsSuccess() {
        // 模型已经吐完回答、只是 CLI 进程收尾慢：按成功处理，别标失败
        assertThat(CodeBuddyCliClient.timeoutHasOutput(
                new StringBuilder("完整回答"), new StringBuilder())).isTrue();
        assertThat(CodeBuddyCliClient.timeoutHasOutput(
                new StringBuilder(), new StringBuilder("思考过程"))).isTrue();
    }

    @Test
    void timeoutWithoutOutputIsFailure() {
        assertThat(CodeBuddyCliClient.timeoutHasOutput(
                new StringBuilder(), new StringBuilder())).isFalse();
        assertThat(CodeBuddyCliClient.timeoutHasOutput(null, null)).isFalse();
    }

    @Test
    void translatesCommonFailures() {
        assertThat(CodeBuddyCliClient.friendlyError("Authentication required. Please use /login", 1))
                .contains("未登录");
        assertThat(CodeBuddyCliClient.friendlyError("Error: listen EADDRINUSE", 1))
                .contains("端口被占用");
        assertThat(CodeBuddyCliClient.friendlyError("", 7)).contains("退出码 7");
    }

    /** 超长对话的两类报错要翻成用户能操作的建议，而不是甩一串英文/命令行原文。 */
    @Test
    void translatesTooLongErrors() {
        assertThat(CodeBuddyCliClient.friendlyError("命令行太长。", 1))
                .contains("新开一个会话");
        assertThat(CodeBuddyCliClient.friendlyError("Error: prompt is too long: context length exceeded", 1))
                .contains("上下文太长");
    }

    /** Windows 上 CLI 的 stderr 常是 GBK；按 UTF-8 硬读会把中文错误变成一串问号。 */
    @Test
    void decodesGbkStderrInsteadOfMojibake() throws Exception {
        byte[] gbk = "上下文太长了".getBytes("GBK");
        assertThat(CodeBuddyCliClient.decodeStderr(gbk)).isEqualTo("上下文太长了");
        // 合法 UTF-8 仍按 UTF-8 解，不能误判成 GBK
        assertThat(CodeBuddyCliClient.decodeStderr("请求超时".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isEqualTo("请求超时");
        assertThat(CodeBuddyCliClient.decodeStderr(new byte[0])).isEmpty();
    }

    /**
     * 宿主（桌面端 / IDE 集成）会注入自己的会话令牌，子进程继承后会覆盖用户终端里的登录态，
     * 表现为 401。所以只把系统变量传给 CLI。
     */
    @Test
    void childProcessOnlySeesSystemEnvironment() {
        ProcessBuilder builder = new ProcessBuilder("cmd", "/c", "echo", "hi");
        builder.environment().put("CODEBUDDY_AUTH_TOKEN", "stale");
        builder.environment().put("WORKBUDDY_VLM_AUTH_TOKEN", "stale");
        builder.environment().put("http_proxy", "http://127.0.0.1:1");

        CodeBuddyCliClient.prepareEnvironment(builder);

        assertThat(builder.environment()).doesNotContainKey("CODEBUDDY_AUTH_TOKEN");
        assertThat(builder.environment()).doesNotContainKey("WORKBUDDY_VLM_AUTH_TOKEN");
        assertThat(builder.environment()).doesNotContainKey("http_proxy");
        assertThat(builder.environment()).containsKey("PATH");
        assertThat(builder.environment().get("NO_COLOR")).isEqualTo("1");
    }

    /**
     * 回归：多轮历史拼出来的 prompt 一定含换行。作为命令行参数传时 Windows 会截断到第一行，
     * CLI 拿不到真正的问题就正常退出但不输出（现场表现为「模型没有返回内容」）。
     * 所以含换行的内容必须走 stdin，不能用命令行参数。
     */
    @Test
    void multilinePromptMustNotGoThroughCommandLine() {
        List<Map<String, Object>> messages = List.of(
                msg("user", "第一轮问题"),
                msg("assistant", "第一轮回答"),
                msg("user", "第二轮问题"));

        String prompt = CodeBuddyCliClient.joinConversation(messages);

        // 拼接结果必然是多行；这正是不能当命令行参数传的依据
        assertThat(prompt).contains("\n");
        assertThat(prompt).contains("当前问题");
    }
}
