package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Config;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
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
 * <p>只用它的模型能力：上下文由我们自己拼好传进去。内置工具仍然禁用，
 * 但取数能力通过我们自己的 MCP 端点提供——工具逻辑全在应用内，
 * 既不会执行 CLI 的本地文件操作， dashboardId 也由服务端注入，模型伪造不了。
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
    private final AgentMcpContextStore mcpContexts;
    /** 应用自身端口，CLI 的 MCP 客户端要连回来取数。 */
    private final int serverPort;

    public CodeBuddyCliClient(ObjectMapper json, AgentProperties properties,
                              AgentMcpContextStore mcpContexts,
                              @Value("${server.port:8080}") int serverPort) {
        this.json = json;
        this.properties = properties;
        this.mcpContexts = mcpContexts;
        this.serverPort = serverPort;
    }

    @Override
    public OpenAiCompatibleClient.StreamResult stream(Config config, List<Map<String, Object>> messages,
                                                      Consumer<String> onDelta, Consumer<String> onReason,
                                                      List<Map<String, Object>> tools) throws Exception {
        return stream(config, messages, onDelta, onReason, tools, null);
    }

    /** CLI 通道：把当前看板上下文注册成一次性 MCP token，让 CLI 里的模型能调用应用内取数工具。 */
    @Override
    public OpenAiCompatibleClient.StreamResult stream(Config config, List<Map<String, Object>> messages,
                                                      Consumer<String> onDelta, Consumer<String> onReason,
                                                      List<Map<String, Object>> tools,
                                                      AgentToolRegistry.AgentContext ctx) throws Exception {
        AgentProperties.Cli cli = properties.getCli();
        // 命令与模型以「启用中的模型配置」为准，yml 只作兜底：配置页填了就该生效
        String commandText = notBlank(config.command()) ? config.command().trim() : cli.getCommand();
        String modelText = notBlank(config.model()) ? config.model().trim() : cli.getModel();
        if (!notBlank(commandText)) throw new IllegalStateException("CodeBuddy CLI 命令未配置");

        String systemPrompt = joinSystem(messages);
        String userPrompt = joinConversation(messages);
        if (userPrompt.isBlank()) throw new IllegalArgumentException("消息内容不能为空");

        Path systemPromptFile = null;
        String mcpToken = null;
        Path mcpConfigFile = null;
        // Windows 上命令行参数有两个坑：
        //   1) 单条命令行上限约 32KB，长历史会报「命令行太长」；
        //   2) 参数里的换行会被截断——多轮历史拼出来的 prompt 只到第一行就断了，
        //      CLI 拿不到真正的问题，正常退出但不输出（表现为「模型没有返回内容」）。
        // 所以只要内容超过阈值或含换行，就改走 stdin，绕开命令行解析。
        boolean promptViaStdin = userPrompt.length() > INLINE_PROMPT_LIMIT
                || userPrompt.indexOf('\n') >= 0;
        List<String> command = new ArrayList<>();
        command.addAll(baseCommand(commandText));
        command.add("-p");
        if (!promptViaStdin) command.add(userPrompt);
        command.add("--output-format");
        command.add("stream-json");
        command.add("--include-partial-messages");
        command.add("--no-session-persistence");
        command.add("--port");
        command.add("0");
        if (notBlank(modelText)) {
            command.add("--model");
            command.add(modelText);
        }
        // 上下文压缩交给 CLI 自己判断：传 auto 让它跟随真实模型窗口。
        // 不能用模型设置里填的数字——那是按 API 模型写的，CLI 背后可能是窗口小得多的网关模型，
        // 填大了 CLI 会误以为窗口够用而不压缩，直接把超长 prompt 发给上游，报「上下文太长」。
        command.add("--autocompact");
        command.add("auto");
        // 只要这个请求可能用到工具就挂 MCP：
        // 有看板（取数）、开了联网搜索（web_search）、管理员（新建看板 / ETL 提案）都需要。
        // 不能只看 hasDashboard——通用会话里让 AI 新建看板时同样要能调 propose_create_dashboard。
        boolean needsTools = ctx != null && (ctx.hasDashboard() || ctx.allowSearch()
                || ctx.canCreateDashboard() || ctx.canWriteDev());
        if (needsTools) {
            mcpToken = mcpContexts.register(ctx);
            mcpConfigFile = writeMcpConfig(mcpToken);
            command.add("--mcp-config");
            command.add(mcpConfigFile.toString());
            command.add("--strict-mcp-config");
            // 实测结论：--tools "" 会把 MCP 工具一起禁掉；而模型正是靠 ToolSearch +
            // DeferExecuteTool 才调到 MCP 工具（其它内置工具如 Bash/Edit/Read 都不需要）。
            // 因此用白名单只放行这两个元工具 + 本次实际提供给模型的 MCP 工具。
            // 写工具（提案）本身不写库，所以 -y 自动批准也只能批准「生成提案」。
            StringBuilder toolNames = new StringBuilder("ToolSearch,DeferExecuteTool");
            if (tools != null) {
                for (Map<String, Object> spec : tools) {
                    Object fn = spec.get("function");
                    if (fn instanceof Map<?, ?> function) {
                        Object name = function.get("name");
                        if (name != null && !String.valueOf(name).isBlank()) {
                            toolNames.append(",mcp__cdcagent__").append(name);
                        }
                    }
                }
            }
            command.add("--tools");
            command.add(toolNames.toString());
            // -p 非交互模式下工具需预授权；攻击面只剩上面这几个只读 MCP 工具。
            command.add("--settings");
            command.add("{\"enableAllProjectMcpServers\":true,"
                    + "\"permissions\":{\"allow\":[\"mcp__cdcagent\"]}}");
            command.add("-y");
        } else {
            // 没有可查询的看板：内置工具全禁，避免模型执行本地文件操作
            command.add("--tools");
            command.add("");
        }
        if (!systemPrompt.isBlank()) {
            // 同样绕开命令行：系统提示本身就是多行文本，作为参数传会被截断到第一行
            if (systemPrompt.length() <= INLINE_PROMPT_LIMIT && systemPrompt.indexOf('\n') < 0) {
                command.add("--system-prompt");
                command.add(systemPrompt);
            } else {
                systemPromptFile = Files.createTempFile("cdc-agent-system-", ".txt");
                systemPromptFile.toFile().deleteOnExit();
                Files.writeString(systemPromptFile, systemPrompt, StandardCharsets.UTF_8);
                command.add("--system-prompt-file");
                command.add(systemPromptFile.toString());
            }
        }

        Process process = null;
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        // stderr 先按字节收：Windows 上 CLI 常输出 GBK，直接按 UTF-8 解码会把中文错误变成乱码
        ByteArrayOutputStream stderrBytes = new ByteArrayOutputStream();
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

            if (promptViaStdin) {
                // 长 prompt 从 stdin 灌进去，写完立刻关流，CLI 才知道输入结束
                try (OutputStream stdin = process.getOutputStream()) {
                    stdin.write(userPrompt.getBytes(StandardCharsets.UTF_8));
                    stdin.flush();
                } catch (Exception e) {
                    process.destroyForcibly();
                    throw new IllegalStateException("向 CodeBuddy CLI 传递对话内容失败：" + e.getMessage(), e);
                }
            }

            Process running = process;
            Thread errReader = new Thread(() -> {
                try (InputStream errorStream = running.getErrorStream()) {
                    byte[] buffer = new byte[4096];
                    int read;
                    while ((read = errorStream.read(buffer)) != -1) {
                        // 只留前 4000 字节做诊断，避免异常输出把内存吃满
                        int room = 4000 - stderrBytes.size();
                        if (room > 0) stderrBytes.write(buffer, 0, Math.min(read, room));
                    }
                } catch (Exception ignored) { /* 进程结束时读不到属正常 */ }
            });
            errReader.setDaemon(true);
            errReader.start();

            // 读取必须放在独立线程：主线程直接读流会阻塞在 readLine 上，CLI 卡住时超时判断永远走不到
            java.util.concurrent.atomic.AtomicReference<Exception> readFailure =
                    new java.util.concurrent.atomic.AtomicReference<>();
            // 只要还在吐数据就不算超时：模型持续返回时不能掐断，只有长时间静默才中止
            final java.util.concurrent.atomic.AtomicLong lastOutputAt =
                    new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
            Thread outReader = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isBlank()) continue;
                        lastOutputAt.set(System.currentTimeMillis());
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
                                        : (content.length() > 0 ? content.toString()
                                                : decodeStderr(stderrBytes.toByteArray()));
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

            // 静默超时：CLI 只要还在输出就一直等，连续 N 秒没有任何数据才中止。
            // 以前按总时长掐断，模型答到一半（尤其多轮工具调用）会被误杀。
            long idleMillis = Math.max(30, cli.getTimeoutSeconds()) * 1000L;
            boolean finished = false;
            while (!finished) {
                finished = process.waitFor(500, TimeUnit.MILLISECONDS);
                if (finished) break;
                if (readFailure.get() != null) {
                    // 读线程已失败（例如用户点了停止），没必要继续等
                    process.destroyForcibly();
                    break;
                }
                if (System.currentTimeMillis() - lastOutputAt.get() > idleMillis) {
                    process.destroyForcibly();
                    outReader.join(2000);
                    // 静默超时但已经收到正文：模型其实回答完了，只是 CLI 收尾（如 MCP 会话关闭）慢。
                    // 这种情况按成功返回，否则用户会看到「有完整回答却标失败」的错乱界面。
                    if (timeoutHasOutput(content, reasoning)) {
                        log.warn("CodeBuddy CLI 连续 {} 秒无输出，但已收到内容（{} 字），按成功处理",
                                cli.getTimeoutSeconds(), content.length());
                        return new OpenAiCompatibleClient.StreamResult(content.toString(), reasoning.toString(),
                                promptTokensHolder.get(), completionTokensHolder.get(), totalTokensHolder.get(), List.of());
                    }
                    throw new IllegalStateException("CodeBuddy CLI 连续 " + cli.getTimeoutSeconds()
                            + " 秒没有任何返回，已中止。可以重试，或换用 API 类型的模型。");
                }
            }
            outReader.join(5000);
            if (readFailure.get() != null) throw readFailure.get();
            promptTokens = promptTokensHolder.get();
            completionTokens = completionTokensHolder.get();
            totalTokens = totalTokensHolder.get();
            String errors = decodeStderr(stderrBytes.toByteArray());
            if (process.exitValue() != 0 && content.isEmpty()) {
                throw new IllegalStateException(friendlyError(errors, process.exitValue()));
            }
            if (content.isEmpty() && errors.contains("Authentication required")) {
                throw new IllegalStateException("CodeBuddy CLI 未登录，请先在终端执行 codebuddy 完成登录");
            }
            if (content.isEmpty()) {
                // 空返回时把退出码、输入方式和 stderr 打出来，下次复现能直接定位是哪一环
                log.warn("CodeBuddy CLI 未返回正文：exit={} viaStdin={} promptLen={} stderr={}",
                        process.exitValue(), promptViaStdin, userPrompt.length(),
                        errors.isEmpty() ? "(空)" : errors.substring(0, Math.min(errors.length(), 400)));
            }
            return new OpenAiCompatibleClient.StreamResult(content.toString(), reasoning.toString(),
                    promptTokens, completionTokens, totalTokens, List.of());
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (systemPromptFile != null) {
                try { Files.deleteIfExists(systemPromptFile); } catch (Exception ignored) { }
            }
            // 临时 MCP 配置与一次性 token 用完即销，绝不留垃圾文件
            if (mcpConfigFile != null) {
                try { Files.deleteIfExists(mcpConfigFile); } catch (Exception ignored) { }
            }
            if (mcpToken != null) mcpContexts.remove(mcpToken);
        }
    }

    /**
     * 写一份临时的 mcp.json，指向应用自己的 MCP 端点。
     *
     * <p>用 --mcp-config 从临时文件加载，配合 --strict-mcp-config 忽略其他所有 MCP 配置，
     * 既不污染项目目录，也不会和别的请求共享同一份配置（每个请求独立文件）。
     */
    private Path writeMcpConfig(String token) throws Exception {
        String url = "http://127.0.0.1:" + serverPort + "/mcp/agent";
        // server 名不带连字符：CLI 把权限规则里的连字符规范化成下划线，用纯字母避免歧义
        String config = "{\"mcpServers\":{\"cdcagent\":{\"type\":\"http\",\"url\":" + quote(url)
                + ",\"headers\":{\"X-CDC-MCP-Token\":" + quote(token) + "}}}}";
        Path file = Files.createTempFile("cdc-agent-mcp-", ".json");
        // 双保险：请求正常结束由 finally 删除；若进程被强杀/JVM 退出，deleteOnExit 兜底清理
        file.toFile().deleteOnExit();
        Files.writeString(file, config, StandardCharsets.UTF_8);
        return file;
    }

    private static String quote(String text) {
        if (text == null) return "\"\"";
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * 超时后是否按成功处理：已经收到正文/思考就说明模型回答完了，只是进程收尾慢，
     * 不该让用户看到「有完整回答却标失败」。
     */
    static boolean timeoutHasOutput(StringBuilder content, StringBuilder reasoning) {
        return (content != null && content.length() > 0) || (reasoning != null && reasoning.length() > 0);
    }

    /**
     * 解码 CLI 的 stderr。
     *
     * <p>Windows 上子进程的控制台输出常是系统代码页（简体中文为 GBK/cp936），
     * 直接按 UTF-8 解码会把「请求太频繁」这类中文错误变成一串替换字符。
     * 先严格按 UTF-8 解，只要有一个非法字节就整段改用 GBK 重解。
     */
    static String decodeStderr(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return text.trim();
        } catch (CharacterCodingException e) {
            // 不是合法 UTF-8：按 Windows 中文代码页重解，仍解不出就退回宽松 UTF-8
            try {
                return new String(bytes, Charset.forName("GBK")).trim();
            } catch (Exception ignored) {
                return new String(bytes, StandardCharsets.UTF_8).trim();
            }
        }
    }

    /** 把未登录、找不到命令这类常见失败翻成人能看懂的话。 */
    static String friendlyError(String stderr, int exitCode) {
        String text = stderr == null ? "" : stderr.trim();
        if (isAuthError(text)) return "CodeBuddy CLI 未登录，请先在终端执行 codebuddy 完成登录";
        if (text.contains("EADDRINUSE")) return "CodeBuddy CLI 端口被占用，请稍后重试";
        // 这两类本质是「这次对话太长」，给用户一个能立刻执行的动作，而不是丢一串英文
        String lower = text.toLowerCase();
        if (text.contains("命令行太长") || lower.contains("command line is too long")) {
            return "这次对话的内容太长，超出了系统能传给模型的长度。可以新开一个会话继续，"
                    + "或把问题拆小一点再问。";
        }
        if (text.contains("上下文太长") || lower.contains("context length") || lower.contains("too many tokens")) {
            return "这次对话的上下文太长了，模型装不下。可以新开一个会话继续，"
                    + "或在模型设置里换一个上下文更大的模型。";
        }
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
