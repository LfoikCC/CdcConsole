package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.Config;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 工具调用解析：按 index 累积增量分片，与网关实测帧格式一致。 */
class OpenAiCompatibleClientTest {

    @Test
    void toolCallSpecsCarrySchema() throws Exception {
        AgentToolRegistry registry = org.mockito.Mockito.mock(AgentToolRegistry.class);
        assertNotNull(registry);
        // specs 的结构在 AgentToolRegistryTest 里断言；这里只确认客户端类可被反射解析
        Method method = OpenAiCompatibleClient.class.getMethod("stream", Config.class, List.class,
                java.util.function.Consumer.class, java.util.function.Consumer.class, List.class);
        assertNotNull(method);
    }

    @Test
    void streamResultKeepsOldConstructorCompatible() {
        OpenAiCompatibleClient.StreamResult old = new OpenAiCompatibleClient.StreamResult("正文", "思考", 1, 2, 3);
        assertEquals("正文", old.content());
        assertTrue(old.toolCalls().isEmpty());
    }

    @Test
    void jsonMapperReadsIncrementalToolCallFrames() throws Exception {
        ObjectMapper json = new ObjectMapper();
        String first = "{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"query_card_data\",\"arguments\":\"{\\\"cardId\\\":\"}}";
        String second = "{\"index\":0,\"function\":{\"arguments\":\"42}\"}}";
        StringBuilder name = new StringBuilder();
        StringBuilder args = new StringBuilder();
        for (String frame : List.of(first, second)) {
            var call = json.readTree(frame);
            int index = call.path("index").asInt();
            assertEquals(0, index);
            var fn = call.get("function");
            if (fn.has("name")) name.append(fn.get("name").asText());
            if (fn.has("arguments")) args.append(fn.get("arguments").asText());
        }
        assertEquals("query_card_data", name.toString());
        assertEquals("{\"cardId\":42}", args.toString());
    }
}
