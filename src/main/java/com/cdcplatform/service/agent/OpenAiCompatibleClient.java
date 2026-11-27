package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.Config;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
public class OpenAiCompatibleClient {
    private static final long IDLE_TIMEOUT_MS = 60_000;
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

    public record StreamResult(String content, String reasoning, Integer promptTokens,
                               Integer completionTokens, Integer totalTokens) {}

    public OpenAiCompatibleClient(ObjectMapper json) {
        this.json = json;
    }

    public StreamResult stream(Config config, List<Map<String, Object>> messages,
                               Consumer<String> onDelta, Consumer<String> onReason)
            throws Exception {
        if (config == null || config.baseUrl() == null || config.baseUrl().isBlank()
                || config.model() == null || config.model().isBlank()) {
            throw new IllegalStateException("智能体服务未配置");
        }
        String base = config.baseUrl().replaceAll("/+$", "");
        String body = json.writeValueAsString(Map.of(
                "model", config.model(),
                "messages", messages,
                "stream", true,
                "stream_options", Map.of("include_usage", true),
                "max_tokens", config.maxTokens()));

        var request = HttpRequest.newBuilder(URI.create(base + "/chat/completions"))
                .timeout(Duration.ofSeconds(Math.max(30, config.timeoutSeconds())))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + (config.apiKey() == null ? "" : config.apiKey()))
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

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
            Integer pin = null, pout = null, total = null;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lastByte.set(System.nanoTime());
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
                    }
                }
            }
            return new StreamResult(content.toString(), reasoning.toString(), pin, pout, total);
        } finally {
            watchdog.cancel(false);
        }
    }

    private static Integer intOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asInt();
    }

    /** 上游错误正文可能回显 apiKey，脱敏并截短后再给用户看。 */
    private static String clean(String text, String key) {
        String value = text == null ? "" : text.replace("\r", " ").replace("\n", " ");
        if (key != null && !key.isBlank()) value = value.replace(key, "***");
        return value.length() > 500 ? value.substring(0, 500) + "…" : value;
    }
}
