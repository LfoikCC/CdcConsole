package com.cdcplatform.service.agent.search;

import com.cdcplatform.model.agent.AgentModels.SearchStatus;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 搜索结果的进程内缓存。
 *
 * <p>同一句话反复问很常见（尤其浮窗里改措辞重发），缓存能省掉整轮抓取。
 * 结果都是公开网页摘要，不含用户数据，所以按 query 全局缓存即可。
 *
 * <p>失败结果的 TTL 故意压到 60 秒：用户连续重试时不至于把对端打爆，又能很快恢复。
 */
public final class SearchResultCache {

    private record Entry(SearchOutcome outcome, long expiresAt) { }

    private final int maxEntries;
    private final long ttlSeconds;
    private final Map<String, Entry> map;

    public SearchResultCache(int maxEntries, int ttlSeconds) {
        this.maxEntries = Math.max(1, maxEntries);
        this.ttlSeconds = Math.max(0, ttlSeconds);
        this.map = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                return size() > SearchResultCache.this.maxEntries;
            }
        });
    }

    public SearchOutcome get(String key) {
        if (ttlSeconds == 0) return null;
        Entry entry = map.get(key);
        if (entry == null) return null;
        if (entry.expiresAt() < System.currentTimeMillis()) {
            map.remove(key);
            return null;
        }
        return entry.outcome();
    }

    public void put(String key, SearchOutcome outcome) {
        if (ttlSeconds == 0 || outcome == null) return;
        long ttl = outcome.status() == SearchStatus.FAILED ? Math.min(ttlSeconds, 60) : ttlSeconds;
        map.put(key, new Entry(outcome, System.currentTimeMillis() + ttl * 1000));
    }

    /** 清掉过期条目，避免长期运行后内存里全是死数据。 */
    public void sweep() {
        long now = System.currentTimeMillis();
        synchronized (map) {
            map.entrySet().removeIf(entry -> entry.getValue().expiresAt() < now);
        }
    }

    public int size() {
        return map.size();
    }
}
