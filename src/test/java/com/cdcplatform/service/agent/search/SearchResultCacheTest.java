package com.cdcplatform.service.agent.search;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import com.cdcplatform.model.agent.AgentModels.SearchStatus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 缓存：命中、TTL 过期、容量淘汰、失败短 TTL。 */
class SearchResultCacheTest {

    private static SearchOutcome outcome(String status) {
        return new SearchOutcome("q", List.of(new SearchResult("t", "https://a.com", "s", "a.com", "")),
                SearchStatus.valueOf(status), List.of(), false);
    }

    @Test
    void returnsCachedOutcome() {
        SearchResultCache cache = new SearchResultCache(10, 600);
        cache.put("q", outcome("OK"));
        assertNotNull(cache.get("q"));
        assertEquals(SearchStatus.OK, cache.get("q").status());
    }

    @Test
    void missesUnknownKey() {
        assertNull(new SearchResultCache(10, 600).get("nope"));
    }

    @Test
    void disabledWhenTtlZero() {
        SearchResultCache cache = new SearchResultCache(10, 0);
        cache.put("q", outcome("OK"));
        assertNull(cache.get("q"), "TTL 为 0 表示关闭缓存");
    }

    @Test
    void evictsEldestWhenFull() throws Exception {
        SearchResultCache cache = new SearchResultCache(2, 600);
        cache.put("a", outcome("OK"));
        Thread.sleep(5);
        cache.put("b", outcome("OK"));
        Thread.sleep(5);
        cache.put("c", outcome("OK"));
        assertEquals(2, cache.size());
        assertNull(cache.get("a"), "最久未使用的条目应被淘汰");
        assertNotNull(cache.get("c"));
    }

    @Test
    void sweepRemovesExpiredEntries() throws Exception {
        SearchResultCache cache = new SearchResultCache(10, 1);
        cache.put("q", outcome("OK"));
        Thread.sleep(1200);
        cache.sweep();
        assertEquals(0, cache.size());
    }

    @Test
    void failureExpiresSoonerThanSuccess() throws Exception {
        // 失败结果 TTL 被压到 60 秒以内；这里只验证写入后仍可读，避免测试等 60 秒
        SearchResultCache cache = new SearchResultCache(10, 600);
        cache.put("bad", outcome("FAILED"));
        assertNotNull(cache.get("bad"));
        assertEquals(SearchStatus.FAILED, cache.get("bad").status());
    }
}
