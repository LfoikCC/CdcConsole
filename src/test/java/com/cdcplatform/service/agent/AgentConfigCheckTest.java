package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.Config;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 配置校验要区分通道：CLI 借本机进程，不需要服务地址和密钥。
 *
 * <p>曾经统一要求 baseUrl 非空，导致配置页明明「使用中」却报「智能体模型尚未配置」。
 */
class AgentConfigCheckTest {

    private static Config api(String baseUrl, String model) {
        return new Config(true, baseUrl, "key", model, 2048, 120, "api", "");
    }

    private static Config cli(String command) {
        return new Config(true, "", "", "", 2048, 120, "cli", command);
    }

    @Test
    void cliConfigIsUsableWithoutBaseUrlOrKey() {
        assertThatCode(() -> AgentChatService.requireConfigured(cli("codebuddy")))
                .doesNotThrowAnyException();
    }

    @Test
    void apiConfigStillNeedsBaseUrlAndModel() {
        assertThatCode(() -> AgentChatService.requireConfigured(api("https://api.deepseek.com/v1", "deepseek-chat")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> AgentChatService.requireConfigured(api("", "deepseek-chat")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("尚未配置");
        assertThatThrownBy(() -> AgentChatService.requireConfigured(api("https://api.deepseek.com/v1", "")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("尚未配置");
    }

    @Test
    void disabledOrEmptyConfigIsRejected() {
        assertThatThrownBy(() -> AgentChatService.requireConfigured(
                new Config(false, "https://api.deepseek.com/v1", "key", "deepseek-chat", 2048, 120, "api", "")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AgentChatService.requireConfigured(cli("  ")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AgentChatService.requireConfigured(null))
                .isInstanceOf(IllegalStateException.class);
    }
}
