package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.Config;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 模型调用通道。
 *
 * <p>两种实现：直连 OpenAI 兼容接口，或通过本机 CodeBuddy CLI 复用它的登录额度。
 * 上层只关心「给消息、拿增量」，不关心底下是 HTTP 还是子进程。
 */
public interface AgentModelClient {

    /**
     * 流式生成。
     *
     * @param onDelta  正文增量
     * @param onReason 思考增量
     * @param tools    工具定义；CLI 通道不支持工具，会忽略
     */
    OpenAiCompatibleClient.StreamResult stream(Config config, List<Map<String, Object>> messages,
                                               Consumer<String> onDelta, Consumer<String> onReason,
                                               List<Map<String, Object>> tools) throws Exception;

    default OpenAiCompatibleClient.StreamResult stream(Config config, List<Map<String, Object>> messages,
                                                       Consumer<String> onDelta, Consumer<String> onReason)
            throws Exception {
        return stream(config, messages, onDelta, onReason, null);
    }
}
