package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Config;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 通过本机 CodeBuddy CLI 调用模型，复用它的登录额度，不再单独配 base-url 和 key。
 *
 * <p>只用它的模型能力：上下文由我们自己拼好传进去，CLI 侧关掉工具
 * （{@code --tools ""}），避免用户一句「帮我清理临时文件」真的被执行。
 *
 * <p>输出协议（来自 CLI 自带类型定义）：
 * <pre>
 * {"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"…"}}}
 * {"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"…"}}}
 * {"type":"result","subtype":"success","result":"完整文本","usage":{…}}
 * </pre>
 */
@Component
public class CodeBuddyCliClient implements AgentModelClient {

    private static final Logger log = LoggerFactory.getLogger(CodeBuddyCliClient.class);
    /** 命令行参数过长会被系统截断，超过这个长度就写临时文件。 */
    private static final int INLINE_PROMPT_LIMIT = 6000;

    /** 传给 CLI 子进程的环境变量白名单：够它找到 Node 和临时目录即可。 */
    private static final List<String> SYSTEM_ENV = List.of(
            "PATH", "PATHEXT", "SystemRoot", "windir", "COMSPEC", "TEMP", "TMP",
            "APPDATA", "LOCALAPPDATA", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "HOME",
            "USERNAME", "USERDOMAIN", "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE",
            "OS", "ProgramFiles", "ProgramData", "PUBLIC");

    private final ObjectMapper json;
    private final AgentProperties properties;

    public CodeBuddyCliClient(ObjectMapper json, AgentProperties properties) {
        this.json = json;
        this.properties = properties;
    }

    @Override
    public OpenAiCompatibleClient.StreamResult stream(Config config, List<Map<String, Object>> messages,
                                                      Consumer<String> onDelta, Consumer<String> onReason,
                                                      List<Map<String, Object>> tools) throws Exception {
        AgentProperties.Cli cli = properties.getCli();
        // 命令与模型以「启用中的模型配置」为准，yml 只作兜底：配置页填了就该生效
        String commandText = notBlank(config.command()) ? config.command().trim() : cli.getCommand();
        String modelText = notBlank(config.model()) ? config.model().trim() : cli.getModel();
        if (!notBlank(commandText)) throw new IllegalStateException("CodeBuddy CLI 命令未配置");

        String systemPrompt = joinSystem(messages);
        String userPrompt = joinConversation(messages);
        if (userPrompt.isBlank()) throw new IllegalArgumentException("消息内容不能为空");

        Path systemPromptFile = null;
        List<String> command = new ArrayList<>();
        command.addAll(baseCommand(commandText));
        command.add("-p");
        command.add(userPrompt);
        command.add("--output-format");
        command.add("stream-json");
        command.add("--include-partial-messages");
        command.add("--tools");
        command.add("");
        command.add("--no-session-persistence");
        command.add("--port");
        command.add("0");
        if (notBlank(modelText)) {
            command.add("--model");
            command.add(modelText);
        }
        if (!systemPrompt.isBlank()) {
            if (systemPrompt.length() <= INLINE_PROMPT_LIMIT) {
                command.add("--system-prompt");
                command.add(systemPrompt);
            } else {
                systemPromptFile = Files.createTempFile("cdc-agent-system-", ".txt");
                Files.writeString(systemPromptFile, systemPrompt, StandardCharsets.UTF_8);
                command.add("--system-prompt-file");
                command.add(systemPromptFile.toString());
            }
        }

        Process process = null;
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Integer promptTokens = null;
        Integer completionTokens = null;
        Integer totalTokens = null;
        // 由读线程写入、主线程在进程结束后取出
        java.util.concurrent.atomic.AtomicReference<Integer> promptTokensHolder =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Integer> completionTokensHolder =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Integer> totalTokensHolder =
                new java.util.concurrent.atomic.AtomicReference<>();
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(false);
            prepareEnvironment(builder);
            process = builder.start();

            Process running = process;
            Thread errReader = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(running.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (stderr.length() < 4000) stderr.append(line).append('\n');
                    }
                } catch (Exception ignored) { /* 进程结束时读不到属正常 */ }
            });
            errReader.setDaemon(true);
            errReader.start();

            // 读取必须放在独立线程：主线程直接读流会阻塞在 readLine 上，CLI 卡住时超时判断永远走不到
            java.util.concurrent.atomic.AtomicReference<Exception> readFailure =
                    new java.util.concurrent.atomic.AtomicReference<>();
            Thread outReader = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isBlank()) continue;
                        JsonNode node;
                        try {
                            node = json.readTree(line);
                        } catch (Exception e) {
                            continue;   // 非 JSON 行（启动日志等）直接跳过
                        }
                        String type = node.path("type").asText("");
                        if ("stream_event".equals(type)) {
                            readStreamEvent(node.path("event"), content, reasoning, onDelta, onReason);
                        } else if ("assistant".equals(type)) {
                            // 兜底：没有增量事件时，用整轮消息补齐
                            appendFullMessage(node.path("message"), content, reasoning, onDelta, onReason);
                        } else if ("result".equals(type)) {
                            // CLI 会把「未登录」这类失败也塞进 result 文本，必须按 is_error / subtype 判定，
                            // 否则错误信息会被当成回答内容存下来
                            String subtype = node.path("subtype").asText("");
                            String resultText = node.path("result").asText("");
                            boolean failed = node.path("is_error").asBoolean(false) || subtype.startsWith("error");
                            if (failed) {
                                // result 文本常为空，优先拿已收集的内容或 stderr 作为诊断依据
                                String detail = !resultText.isBlank() ? resultText
                                        : (content.length() > 0 ? content.toString() : stderr.toString());
                                throw new IllegalStateException(friendlyError(detail, 0));
                            }
                            JsonNode usage = node.path("usage");
                            promptTokensHolder.set(intOrNull(usage, "input_tokens"));
                            completionTokensHolder.set(intOrNull(usage, "output_tokens"));
                            Integer in = promptTokensHolder.get();
                            Integer out = completionTokensHolder.get();
                            if (in != null || out != null) {
                                totalTokensHolder.set((in == null ? 0 : in) + (out == null ? 0 : out));
                            }
                            if (content.isEmpty()) {
                                if (isAuthError(resultText)) {
                                    throw new IllegalStateException("CodeBuddy CLI 未登录，请先在终端执行 codebuddy 完成登录");
                                }
                                if (!resultText.isBlank()) {
                                    content.append(resultText);
                                    onDelta.accept(resultText);
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    readFailure.set(e);
                }
            });
            outReader.setDaemon(true);
            outReader.start();

            boolean finished = process.waitFor(cli.getTimeoutSeconds(), TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                outReader.join(2000);
                throw new IllegalStateException("CodeBuddy CLI 超过 " + cli.getTimeoutSeconds()
                        + " 秒没有返回，已中止。可以重试，或换用 API 类型的模型。");
            }
            outReader.join(5000);
            if (readFailure.get() != null) throw readFailure.get();
            promptTokens = promptTokensHolder.get();
            completionTokens = completionTokensHolder.get();
            totalTokens = totalTokensHolder.get();
            String errors = stderr.toString().trim();
            if (process.exitValue() != 0 && content.isEmpty()) {
                throw new IllegalStateException(friendlyError(errors, process.exitValue()));
            }
            if (content.isEmpty() && errors.contains("Authentication required")) {
                throw new IllegalStateException("CodeBuddy CLI 未登录，请先在终端执行 codebuddy 完成登录");
            }
            return new OpenAiCompatibleClient.StreamResult(content.toString(), reasoning.toString(),
                    promptTokens, completionTokens, totalTokens, List.of());
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (systemPromptFile != null) {
                try { Files.deleteIfExists(systemPromptFile); } catch (Exception ignored) { }
            }
        }
    }

    /** 把未登录、找不到命令这类常见失败翻成人能看懂的话。 */
    static String friendlyError(String stderr, int exitCode) {
        String text = stderr == null ? "" : stderr.trim();
        if (isAuthError(text)) return "CodeBuddy CLI 未登录，请先在终端执行 codebuddy 完成登录";
        if (text.contains("EADDRINUSE")) return "CodeBuddy CLI 端口被占用，请稍后重试";
        if (text.isEmpty()) return "CodeBuddy CLI 退出码 " + exitCode;
        return text.length() > 300 ? text.substring(0, 300) : text;
    }

    static boolean isAuthError(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase();
        return lower.contains("authentication required") || lower.contains("/login");
    }

    void readStreamEvent(JsonNode event, StringBuilder content, StringBuilder reasoning,
                                 Consumer<String> onDelta, Consumer<String> onReason) {
        if (!"content_block_delta".equals(event.path("type").asText(""))) return;
        JsonNode delta = event.path("delta");
        String type = delta.path("type").asText("");
        if ("text_delta".equals(type)) {
            String text = delta.path("text").asText("");
            if (!text.isEmpty()) { content.append(text); onDelta.accept(text); }
        } else if ("thinking_delta".equals(type)) {
            String text = delta.path("thinking").asText("");
            if (!text.isEmpty()) { reasoning.append(text); onReason.accept(text); }
        }
    }

    /** 整轮消息兜底：只在增量没拿到内容时使用，避免重复追加。 */
    private void appendFullMessage(JsonNode message, StringBuilder content, StringBuilder reasoning,
                                   Consumer<String> onDelta, Consumer<String> onReason) {
        if (content.length() > 0 || reasoning.length() > 0) return;
        for (JsonNode block : message.path("content")) {
            String type = block.path("type").asText("");
            if ("text".equals(type)) {
                String text = block.path("text").asText("");
                if (text.isEmpty()) continue;
                // CLI 未登录时会把提示当成 assistant 正文输出，必须在这里拦下，
                // 否则用户会看到一段「Authentication required」被当作回答
                if (isAuthError(text)) {
                    throw new IllegalStateException("CodeBuddy CLI 未登录，请先在终端执行 codebuddy 完成登录");
                }
                content.append(text);
                onDelta.accept(text);
            } else if ("thinking".equals(type)) {
                String text = block.path("thinking").asText("");
                if (!text.isEmpty()) { reasoning.append(text); onReason.accept(text); }
            }
        }
    }

    /**
     * CLI 运行只需要系统变量。宿主进程（桌面端、IDE 集成）常注入自己的会话令牌和网关变量，
     * 子进程继承后会覆盖用户在终端里的登录态，表现为 401 Authentication required。
     *
     * <p>所以清空后按白名单重建，CLI 只能读到自己的配置文件。
     */
    static void prepareEnvironment(ProcessBuilder builder) {
        Map<String, String> inherited = new LinkedHashMap<>(builder.environment());
        builder.environment().clear();
        for (String name : SYSTEM_ENV) {
            String value = inherited.get(name);
            if (value == null) {
                for (Map.Entry<String, String> entry : inherited.entrySet()) {
                    if (entry.getKey().equalsIgnoreCase(name)) {
                        value = entry.getValue();
                        break;
                    }
                }
            }
            if (value != null) builder.environment().put(name, value);
        }
        builder.environment().put("NO_COLOR", "1");
        builder.environment().put("FORCE_COLOR", "0");
    }

    private List<String> baseCommand(String rawCommand) {
        List<String> command = new ArrayList<>();
        String raw = rawCommand == null || rawCommand.isBlank() ? "codebuddy" : rawCommand.trim();
        if (System.getProperty("os.name", "").toLowerCase().contains("win")
                && !raw.contains(" ") && !raw.toLowerCase().endsWith(".exe")) {
            // Windows 下 npm 装的是 .cmd，必须经 cmd 才能启动
            command.add("cmd");
            command.add("/c");
        }
        command.add(raw);
        return command;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /** 所有 system 消息拼成 CLI 的系统提示词（我们的助手人设 + 搜索资料）。 */
    static String joinSystem(List<Map<String, Object>> messages) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> message : messages) {
            if (!"system".equals(String.valueOf(message.get("role")))) continue;
            Object value = message.get("content");
            if (value instanceof String text && !text.isBlank()) {
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(text);
            }
        }
        return sb.toString();
    }

    /** 其余消息拼成一段对话文本，交给 -p。 */
    static String joinConversation(List<Map<String, Object>> messages) {
        List<String> turns = new ArrayList<>();
        String current = "";
        for (Map<String, Object> message : messages) {
            String role = String.valueOf(message.get("role"));
            if ("system".equals(role)) continue;
            Object value = message.get("content");
            String text = value instanceof String s ? s : flattenParts(value);
            if (text.isBlank()) continue;
            if ("user".equals(role)) {
                current = text;
            } else if ("assistant".equals(role)) {
                turns.add("用户：" + current + "\n助手：" + text);
                current = "";
            }
        }
        if (turns.isEmpty()) return current;
        StringBuilder sb = new StringBuilder("以下是此前的对话，请据此保持连贯：\n");
        for (String turn : turns) sb.append(turn).append("\n\n");
        sb.append("当前问题：\n").append(current);
        return sb.toString();
    }

    /** 多模态 content 数组里只取文本部分，图片附件在 CLI 模式下忽略。 */
    static String flattenParts(Object value) {
        if (!(value instanceof List<?> list)) return "";
        StringBuilder sb = new StringBuilder();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map && "text".equals(String.valueOf(map.get("type")))) {
                Object text = map.get("text");
                if (text != null) sb.append(text);
            }
        }
        return sb.toString();
    }

    private static Integer intOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() ? value.asInt() : null;
    }
}
