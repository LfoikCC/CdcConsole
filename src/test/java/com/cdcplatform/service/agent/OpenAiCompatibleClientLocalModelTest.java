package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.Config;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本机推理服务（MTPLX / Ollama / LM Studio）的兼容性：
 * 它们通常不校验密钥，客户端不能发 "Bearer " 这种空令牌；max_tokens 为 0 时不该下发。
 */
class OpenAiCompatibleClientLocalModelTest {

    private HttpServer server;
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private final AtomicReference<String> authHeader = new AtomicReference<>();
    private final List<String> deltas = new ArrayList<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String body = """
                    data: {"choices":[{"index":0,"delta":{"content":"好"}}]}
                    
                    data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":1,"total_tokens":11}}
                    
                    data: [DONE]
                    
                    """;
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private Config config(String apiKey, int maxTokens) {
        return new Config(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                apiKey, "mtplx-inkling-2-mini-bare-speed", maxTokens, 60, "api", "");
    }

    @Test
    void emptyApiKeySendsNoAuthorizationHeader() throws Exception {
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(new ObjectMapper());
        var result = client.stream(config("", 512), List.of(Map.of("role", "user", "content", "说一个字：好")),
                deltas::add, text -> { });

        assertEquals("好", result.content());
        assertEquals(11, result.totalTokens());
        assertNull(authHeader.get(), "本机服务不应收到空 Bearer 头");
    }

    @Test
    void realApiKeyIsStillSent() throws Exception {
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(new ObjectMapper());
        client.stream(config("sk-test-123", 512), List.of(Map.of("role", "user", "content", "hi")),
                text -> { }, text -> { });

        assertEquals("Bearer sk-test-123", authHeader.get());
    }

    @Test
    void zeroMaxTokensOmitsTheField() throws Exception {
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(new ObjectMapper());
        client.stream(config("", 0), List.of(Map.of("role", "user", "content", "hi")),
                text -> { }, text -> { });

        assertFalse(requestBody.get().contains("max_tokens"), "max_tokens=0 表示交给服务端默认，不该下发");
    }

    @Test
    void positiveMaxTokensIsSent() throws Exception {
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(new ObjectMapper());
        client.stream(config("", 1024), List.of(Map.of("role", "user", "content", "hi")),
                text -> { }, text -> { });

        assertTrue(requestBody.get().contains("\"max_tokens\":1024"));
    }
}
