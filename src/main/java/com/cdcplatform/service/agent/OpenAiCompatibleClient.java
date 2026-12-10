package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.Config;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * OpenAI 兼容接口的最小流式客户端。
 *
 * <p>项目没有 webflux/webclient，用 JDK HttpClient 就够了：逐行读 {@code data:} 帧，
 * 拿到 delta.content 就回调上层推 SSE。整个调用由 AgentStreamRegistry 放在虚拟线程里跑，
 * 不占 Tomcat 请求线程。
 */
@Component
public class OpenAiCompatibleClient implements AgentModelClient {
    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleClient.class);
    /** 工具回灌后模型要重新读上下文，首 token 可能很慢；给足 3 分钟避免误杀。 */
    private static final long IDLE_TIMEOUT_MS = 180_000;
    private final ObjectMapper json;
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "agent-stream-watchdog");
        t.setDaemon(true);
        return t;
    });
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    /** 工具调用：name 与 arguments 都是增量分片，按 index 累积后在 [DONE] 时组完整。 */
    public record ToolCall(String id, String name, String arguments) {}

    public record StreamResult(String content, String reasoning, Integer promptTokens,
                               Integer completionTokens, Integer totalTokens, List<ToolCall> toolCalls) {
        public StreamResult(String content, String reasoning, Integer pin, Integer pout, Integer total) {
            this(content, reasoning, pin, pout, total, List.of());
        }
    }

    public OpenAiCompatibleClient(ObjectMapper json) {
        this.json = json;
    }

    public StreamResult stream(Config config, List<Map<String, Object>> messages,
                               Consumer<String> onDelta, Consumer<String> onReason)
            throws Exception {
        return stream(config, messages, onDelta, onReason, null);
    }

    public StreamResult stream(Config config, List<Map<String, Object>> messages,
                               Consumer<String> onDelta, Consumer<String> onReason,
                               List<Map<String, Object>> tools)
            throws Exception {
        if (config == null || config.baseUrl() == null || config.baseUrl().isBlank()
                || config.model() == null || config.model().isBlank()) {
            throw new IllegalStateException("智能体服务未配置");
        }
        String base = config.baseUrl().replaceAll("/+$", "");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", config.model());
        payload.put("messages", messages);
        payload.put("stream", true);
        payload.put("stream_options", Map.of("include_usage", true));
        if (config.maxTokens() > 0) payload.put("max_tokens", config.maxTokens());
        if (tools != null && !tools.isEmpty()) {
            payload.put("tools", tools);
            payload.put("tool_choice", "auto");
        }
        String body = json.writeValueAsString(payload);

        var builder = HttpRequest.newBuilder(URI.create(base + "/chat/completions"))
                .timeout(Duration.ofSeconds(Math.max(30, config.timeoutSeconds())))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                // 本地推理服务（MTPLX / Ollama / LM Studio）通常不校验密钥，空密钥时不要发
                // "Bearer "，部分实现会因此直接 401。云端服务仍然照常带。
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            builder.header("Authorization", "Bearer " + config.apiKey().strip());
        }
        var request = builder.build();

        CompletableFuture<HttpResponse<java.io.InputStream>> future = CLIENT.sendAsync(
                request, HttpResponse.BodyHandlers.ofInputStream());
        AtomicLong lastByte = new AtomicLong(System.nanoTime());
        var watchdog = WATCHDOG.scheduleAtFixedRate(() -> {
            if (System.nanoTime() - lastByte.get() > Duration.ofMillis(IDLE_TIMEOUT_MS).toNanos()) {
                future.cancel(true);
            }
        }, 5, 5, TimeUnit.SECONDS);

        try {
            HttpResponse<java.io.InputStream> response = future.get(Math.max(30, config.timeoutSeconds()), TimeUnit.SECONDS);
            if (response.statusCode() / 100 != 2) {
                String upstream = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                throw new IllegalStateException("模型服务返回 " + response.statusCode() + "：" + clean(upstream, config.apiKey()));
            }
            StringBuilder content = new StringBuilder();
            StringBuilder reasoning = new StringBuilder();
            StringBuilder rawHead = new StringBuilder();
            Map<Integer, ToolAcc> toolAcc = new LinkedHashMap<>();
            Integer pin = null, pout = null, total = null;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lastByte.set(System.nanoTime());
                    if (rawHead.length() < 1200) rawHead.append(line).append('\n');
                    if (line.isBlank() || line.startsWith(":")) continue;
                    String data = line.startsWith("data:") ? line.substring(5).stripLeading() : null;
                    if (data == null) continue;
                    if ("[DONE]".equals(data)) break;
                    JsonNode node;
                    try {
                        node = json.readTree(data);
                    } catch (Exception ignored) {
                        continue; // 网关偶尔会夹带非 JSON 心跳
                    }
                    if (node == null) continue;
                    if (node.has("error")) {
                        throw new IllegalStateException("模型服务错误：" + clean(node.get("error").toString(), config.apiKey()));
                    }
                    JsonNode usage = node.get("usage");
                    if (usage != null && !usage.isNull()) {
                        pin = intOrNull(usage.get("prompt_tokens"));
                        pout = intOrNull(usage.get("completion_tokens"));
                        total = intOrNull(usage.get("total_tokens"));
                    }
                    JsonNode choices = node.get("choices");
                    if (choices == null || !choices.isArray() || choices.isEmpty()) continue;
                    JsonNode deltaNode = choices.get(0).get("delta");
                    if (deltaNode != null) {
                        // DeepSeek 等网关把思考过程放在 reasoning_content / reasoning，
                        // 与正文分开推给前端，前端折叠展示
                        JsonNode reason = deltaNode.get("reasoning_content");
                        if (reason == null || reason.isNull()) reason = deltaNode.get("reasoning");
                        if (reason != null && !reason.isNull() && !reason.asText().isEmpty()) {
                            String text = reason.asText();
                            reasoning.append(text);
                            if (onReason != null) onReason.accept(text);
                        }
                        JsonNode delta = deltaNode.get("content");
                        if (delta != null && !delta.isNull() && !delta.asText().isEmpty()) {
                            String text = delta.asText();
                            content.append(text);
                            onDelta.accept(text);
                        }
                        // 工具调用按 index 累积：首帧带 id/name，后续帧只有 arguments 分片
                        JsonNode calls = deltaNode.get("tool_calls");
                        if (calls != null && calls.isArray()) {
                            for (JsonNode call : calls) {
                                int index = call.path("index").asInt();
                                ToolAcc acc = toolAcc.computeIfAbsent(index, key -> new ToolAcc());
                                JsonNode id = call.get("id");
                                if (id != null && !id.isNull() && !id.asText().isEmpty()) acc.id = id.asText();
                                JsonNode fn = call.get("function");
                                if (fn != null && !fn.isNull()) {
                                    JsonNode name = fn.get("name");
                                    if (name != null && !name.isNull()) acc.name.append(name.asText());
                                    JsonNode args = fn.get("arguments");
                                    if (args != null && !args.isNull()) acc.arguments.append(args.asText());
                                }
                            }
                        }
                    }
                }
            }
            List<ToolCall> calls = new ArrayList<>();
            toolAcc.forEach((index, acc) -> calls.add(new ToolCall(acc.id, acc.name.toString(), acc.arguments.toString())));
            if (content.length() == 0 && reasoning.length() == 0 && calls.isEmpty()) {
                // 空回答必须能诊断：网关可能只回了心跳/[DONE]，也可能把内容放在非常规字段
                log.warn("模型返回空内容 model={} status={} usage={}/{}/{} raw={}",
                        config.model(), response.statusCode(), pin, pout, total, rawHead);
            }
            return new StreamResult(content.toString(), reasoning.toString(), pin, pout, total, calls);
        } finally {
            watchdog.cancel(false);
        }
    }

    private static final class ToolAcc {
        String id = "";
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
    }

    private static Integer intOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asInt();
    }

    /** 上游错误正文可能回显 apiKey，脱敏并截短后再给用户看。 */
    private static String clean(String text, String key) {
        String value = text == null ? "" : text.replace("\r", " ").replace("\n", " ");
        if (key != null && !key.isBlank()) value = value.replace(key, "***");
        // 网关错误体是 {"error":{"message":"…","type":"…","code":"…"}}：
        // 只取 message，别把整段 JSON 和充值链接甩给用户。
        try {
            JsonNode node = new ObjectMapper().readTree(value);
            JsonNode error = node == null ? null : node.path("error");
            if (error != null && error.hasNonNull("message")) value = error.get("message").asText();
        } catch (Exception ignored) { /* 非 JSON 错误体就原样显示 */ }
        return value.length() > 300 ? value.substring(0, 300) + "…" : value;
    }
}
