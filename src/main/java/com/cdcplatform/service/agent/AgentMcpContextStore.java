package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CLI 通道通过 MCP 调用工具时，用一次性 token 关联「当前是谁、哪个看板」。
 *
 * <p>MCP server 是独立进程，拿不到 HTTP 会话；CLI 子进程也不带登录态。
 * 因此在发起 CLI 请求前注册一个短时效 token，写进临时 mcp.json 的 header，
 * MCP 端点凭 token 取出上下文。token 一次性、用完即销、过期自动清理，
 * 且带上界防止异常退出时堆积。
 */
@Component
public class AgentMcpContextStore {
    /** 工具调用合法性之外的兜底：token 最长存活 3 分钟，足够一次 CLI 生成。 */
    private static final long TTL_MILLIS = 3 * 60 * 1000L;
    /** 极端情况下的硬上限，超过就淘汰最早的。 */
    private static final int MAX_ENTRIES = 256;

    private static final class Entry {
        final AgentToolRegistry.AgentContext context;
        final Instant expiresAt;

        Entry(AgentToolRegistry.AgentContext context, Instant expiresAt) {
            this.context = context;
            this.expiresAt = expiresAt;
        }

        boolean expired() { return Instant.now().isAfter(expiresAt); }
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    /** 按 assistantId 收集本次消息的按需搜索结果，生成结束后由 ChatService drain。 */
    private final ConcurrentHashMap<Long, SearchBag> searchBags = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    private static final class SearchBag {
        final List<SearchResult> results = new ArrayList<>();
        volatile String query = "";
        final Instant expiresAt = Instant.now().plusMillis(TTL_MILLIS);
        boolean expired() { return Instant.now().isAfter(expiresAt); }
    }

    /** 本次按需搜索的关键词，用于落库展示。 */
    public record CollectedSearch(String query, List<SearchResult> results) { }

    /** 注册一个上下文，返回一次性 token。 */
    public String register(AgentToolRegistry.AgentContext context) {
        sweep();
        if (entries.size() >= MAX_ENTRIES) {
            entries.keySet().stream().findFirst().ifPresent(entries::remove);
        }
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        entries.put(token, new Entry(context, Instant.now().plusMillis(TTL_MILLIS)));
        return token;
    }

    /** 取出上下文；找不到或过期都返回 null。不做自动删除，由调用方在 finally 里 remove。 */
    public AgentToolRegistry.AgentContext get(String token) {
        if (token == null || token.isBlank()) return null;
        Entry entry = entries.get(token);
        if (entry == null) return null;
        if (entry.expired()) {
            entries.remove(token, entry);
            return null;
        }
        return entry.context;
    }

    /** 请求结束后注销。 */
    public void remove(String token) {
        if (token != null) entries.remove(token);
    }

    /** MCP 工具执行 web_search 后，把结果收集到这条消息（按 assistantId 关联）。 */
    public void collectSearch(long assistantId, String query, List<SearchResult> results) {
        if (assistantId <= 0 || results == null || results.isEmpty()) return;
        SearchBag bag = searchBags.computeIfAbsent(assistantId, key -> new SearchBag());
        synchronized (bag.results) {
            bag.results.addAll(results);
            if (!bag.query.isEmpty()) bag.query += "；";
            bag.query += query == null ? "" : query;
        }
    }

    /** 生成结束后取出并清空这条消息收集到的搜索结果，用于落库与来源展示。 */
    public CollectedSearch drainSearches(long assistantId) {
        SearchBag bag = searchBags.get(assistantId);
        if (bag == null) return null;
        List<SearchResult> copy;
        String query;
        synchronized (bag.results) {
            copy = new ArrayList<>(bag.results);
            query = bag.query;
            bag.results.clear();
        }
        searchBags.remove(assistantId, bag);
        return copy.isEmpty() ? null : new CollectedSearch(query, copy);
    }

    /** 清理全部过期项。 */
    private void sweep() {
        Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> e = it.next();
            if (e.getValue().expired()) it.remove();
        }
        Iterator<Map.Entry<Long, SearchBag>> bags = searchBags.entrySet().iterator();
        while (bags.hasNext()) {
            if (bags.next().getValue().expired()) bags.remove();
        }
    }

    /** 仅供诊断：当前存活的 token 数。 */
    int size() { return entries.size(); }
}
