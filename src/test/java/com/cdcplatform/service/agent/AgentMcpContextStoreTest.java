package com.cdcplatform.service.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 一次性 MCP token 的注册、读取与注销。 */
class AgentMcpContextStoreTest {

    private final AgentMcpContextStore store = new AgentMcpContextStore();

    @Test
    void registersAndResolvesContext() {
        var ctx = new AgentToolRegistry.AgentContext(7L, 42L, "view");
        String token = store.register(ctx);

        assertThat(token).isNotBlank();
        assertThat(store.get(token)).isEqualTo(ctx);
    }

    @Test
    void removeInvalidatesToken() {
        var ctx = new AgentToolRegistry.AgentContext(7L, 42L, "view");
        String token = store.register(ctx);
        store.remove(token);

        assertThat(store.get(token)).isNull();
    }

    @Test
    void unknownAndBlankTokensReturnNull() {
        assertThat(store.get(null)).isNull();
        assertThat(store.get("")).isNull();
        assertThat(store.get("not-a-token")).isNull();
    }

    @Test
    void collectsAndDrainsSearchesByAssistantId() {
        var result = new com.cdcplatform.model.agent.AgentModels.SearchResult(
                "标题", "https://example.com", "摘要", null, null, null);
        store.collectSearch(99L, "关键词", List.of(result));

        var collected = store.drainSearches(99L);
        assertThat(collected).isNotNull();
        assertThat(collected.query()).isEqualTo("关键词");
        assertThat(collected.results()).containsExactly(result);
        // drain 后再取应为空
        assertThat(store.drainSearches(99L)).isNull();
    }

    @Test
    void collectSearchIgnoresInvalidAssistant() {
        var result = new com.cdcplatform.model.agent.AgentModels.SearchResult(
                "标题", "https://example.com", "摘要", null, null, null);
        store.collectSearch(0L, "x", List.of(result));
        assertThat(store.drainSearches(0L)).isNull();
    }

    @Test
    void tokensAreUnique() {
        var ctx = new AgentToolRegistry.AgentContext(7L, 42L, "view");
        assertThat(store.register(ctx)).isNotEqualTo(store.register(ctx));
    }
}
