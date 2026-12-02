package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Config;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 按配置选择模型通道：默认直连 OpenAI 兼容接口，开启 CLI 后改走本机 CodeBuddy。
 *
 * <p>做成路由器而不是让调用方判断，是为了让 {@link AgentChatService} 完全不感知底层差异。
 */
@Component
@Primary
public class AgentModelRouter implements AgentModelClient {

    private final OpenAiCompatibleClient http;
    private final CodeBuddyCliClient cli;
    private final AgentProperties properties;

    public AgentModelRouter(OpenAiCompatibleClient http, CodeBuddyCliClient cli, AgentProperties properties) {
        this.http = http;
        this.cli = cli;
        this.properties = properties;
    }

    @Override
    public OpenAiCompatibleClient.StreamResult stream(Config config, List<Map<String, Object>> messages,
                                                      Consumer<String> onDelta, Consumer<String> onReason,
                                                      List<Map<String, Object>> tools) throws Exception {
        return stream(config, messages, onDelta, onReason, tools, null);
    }

    @Override
    public OpenAiCompatibleClient.StreamResult stream(Config config, List<Map<String, Object>> messages,
                                                      Consumer<String> onDelta, Consumer<String> onReason,
                                                      List<Map<String, Object>> tools,
                                                      AgentToolRegistry.AgentContext ctx) throws Exception {
        if (config != null && config.isCli()) {
            return cli.stream(config, messages, onDelta, onReason, tools, ctx);
        }
        return http.stream(config, messages, onDelta, onReason, tools);
    }

    /** 当前是否走 CLI，供状态接口展示。 */
    public boolean cliActive() {
        return properties.getCli().isEnabled();
    }

    /** 该配置是否走 CLI，用于状态展示。 */
    public static boolean isCli(com.cdcplatform.model.agent.AgentModels.Config config) {
        return config != null && config.isCli();
    }
}
