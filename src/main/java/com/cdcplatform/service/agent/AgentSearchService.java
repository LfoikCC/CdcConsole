package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.SearchResult;
import com.cdcplatform.model.agent.AgentModels.SearchStatus;
import com.cdcplatform.service.agent.search.BingProvider;
import com.cdcplatform.service.agent.search.ContentFetcher;
import com.cdcplatform.service.agent.search.SearchFetcher;
import com.cdcplatform.service.agent.search.SearchOutcome;
import com.cdcplatform.service.agent.search.SearchProvider;
import com.cdcplatform.service.agent.search.SearchResultCache;
import com.cdcplatform.service.agent.search.SogouProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 联网搜索：Bing + 搜狗双源并行抓取，合并去重后补前几条正文。
 *
 * <p>不需要任何密钥。设计上把「抓取」当增强项：
 * <ul>
 *   <li>单个源失败只是降级，另一源成功就照常用；</li>
 *   <li>两源都失败返回 {@link SearchStatus#FAILED}，提示词会告诉模型「没查到」而不是让它以为有资料；</li>
 *   <li>正文抓取失败不影响搜索本身。</li>
 * </ul>
 */
@Service
public class AgentSearchService {

    private static final Logger log = LoggerFactory.getLogger(AgentSearchService.class);
    private static final ExecutorService POOL = Executors.newVirtualThreadPerTaskExecutor();
    /** 旧接口固定返回 5 条，保持既有行为与测试。 */
    private static final int LEGACY_MAX_RESULTS = 5;

    private final AgentProperties properties;
    private final List<SearchProvider> providers;
    private final SearchResultCache cache;
    private final ContentFetcher contents;

    /** 单测用：默认配置，不读外部配置也能构造。 */
    AgentSearchService() {
        this(new AgentProperties());
    }

    @Autowired
    public AgentSearchService(AgentProperties properties) {
        this.properties = properties;
        this.providers = List.of(new BingProvider(), new SogouProvider());
        AgentProperties.Search config = properties.getSearch();
        this.cache = new SearchResultCache(config.getCacheMaxEntries(), config.getCacheTtlSeconds());
        this.contents = new ContentFetcher();
    }

    /** 兼容旧调用方：只要结果列表。 */
    public List<SearchResult> search(String query) {
        return searchWithStatus(query).results();
    }

    /** 带状态与失败原因的搜索，供提示词区分「没搜到」和「搜挂了」。 */
    public SearchOutcome searchWithStatus(String query) {
        String normalized = normalize(query);
        if (normalized.isEmpty()) return SearchOutcome.empty(query, SearchStatus.EMPTY);

        AgentProperties.Search config = properties.getSearch();
        if (!config.isEnabled()) return SearchOutcome.empty(normalized, SearchStatus.DISABLED);

        SearchOutcome hit = cache.get(normalized);
        if (hit != null) {
            log.debug("搜索缓存命中：{}", normalized);
            return hit.asCached();
        }
        SearchOutcome outcome = execute(normalized, config);
        cache.put(normalized, outcome);
        return outcome;
    }

    private SearchOutcome execute(String query, AgentProperties.Search config) {
        List<CompletableFuture<ProviderOutcome>> futures = providers.stream()
                .map(provider -> CompletableFuture.supplyAsync(() -> runProvider(provider, query), POOL))
                .toList();
        try {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .orTimeout(config.getBudgetMs(), TimeUnit.MILLISECONDS).join();
        } catch (Exception e) {
            log.warn("联网搜索超出 {}ms 预算，使用已完成的部分", config.getBudgetMs());
        }

        ProviderOutcome missing = new ProviderOutcome("timeout", List.of(), "超时");
        List<ProviderOutcome> outcomes = futures.stream().map(future -> future.getNow(missing)).toList();

        List<SearchResult> merged = merge(outcomes, config.getMaxResults());
        List<String> errors = outcomes.stream()
                .filter(outcome -> outcome.error() != null)
                .map(outcome -> outcome.name() + ": " + outcome.error())
                .toList();

        SearchStatus status;
        if (!merged.isEmpty()) status = SearchStatus.OK;
        else if (errors.size() >= providers.size()) status = SearchStatus.FAILED;
        else status = SearchStatus.EMPTY;
        log.info("联网搜索 [{}] status={} 命中={} 失败源={}", query, status, merged.size(), errors);

        if (status == SearchStatus.OK && config.isFetchContent()) {
            try {
                merged = contents.enrich(merged, config.getContentCount(), config.getContentChars(),
                        Duration.ofMillis(config.getContentTimeoutMs()));
            } catch (Exception e) {
                // 正文抓取是锦上添花，失败绝不影响已经拿到的摘要
                log.warn("正文抓取失败：{}", e.getMessage());
            }
        }
        return new SearchOutcome(query, List.copyOf(merged), status, List.copyOf(errors), false);
    }

    private record ProviderOutcome(String name, List<SearchResult> results, String error) { }

    private ProviderOutcome runProvider(SearchProvider provider, String query) {
        long start = System.currentTimeMillis();
        try {
            List<SearchResult> rows = provider.parse(fetch(provider.buildUrl(query)));
            log.debug("{} 返回 {} 条（{}ms）", provider.name(), rows.size(), System.currentTimeMillis() - start);
            return new ProviderOutcome(provider.name(), rows, null);
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("{} 搜索失败（{}ms）：{}", provider.name(), System.currentTimeMillis() - start, reason);
            return new ProviderOutcome(provider.name(), List.of(), reason);
        }
    }

    /** 双源合并：先按规范化 URL 去重，再按标题兜一层（不同站点转载同一篇）。 */
    private static List<SearchResult> merge(List<ProviderOutcome> outcomes, int maxResults) {
        Map<String, SearchResult> byUrl = new LinkedHashMap<>();
        Set<String> titles = new HashSet<>();
        for (ProviderOutcome outcome : outcomes) {
            for (SearchResult row : outcome.results()) {
                if (byUrl.size() >= maxResults) break;
                String url = normalizeUrl(row.url());
                String title = normalizeTitle(row.title());
                if (url.isEmpty() || byUrl.containsKey(url) || !titles.add(title)) continue;
                byUrl.put(url, row);
            }
        }
        return new ArrayList<>(byUrl.values());
    }

    private static String normalizeUrl(String url) {
        if (url == null || url.isBlank()) return "";
        String value = url.trim();
        int hash = value.indexOf('#');
        if (hash > 0) value = value.substring(0, hash);
        if (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value.toLowerCase(Locale.ROOT);
    }

    private static String normalizeTitle(String title) {
        if (title == null) return "";
        return title.replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）《》]", "").toLowerCase(Locale.ROOT);
    }

    static String normalize(String query) {
        if (query == null) return "";
        String value = query.replaceAll("\\s+", " ").strip();
        return value.length() > 200 ? value.substring(0, 200) : value;
    }

    // ---------- 兼容旧接口：测试与既有调用方仍在用 ----------

    static String buildUrl(String query) {
        return new BingProvider().buildUrl(query);
    }

    static List<SearchResult> parse(String html) {
        return new BingProvider().parse(html).stream().limit(LEGACY_MAX_RESULTS).toList();
    }

    /** 唯一的 HTTP 出口，保留实例方法是为了测试能 spy 打桩。 */
    String fetch(String url) throws Exception {
        return SearchFetcher.get(url, Duration.ofMillis(properties.getSearch().getProviderTimeoutMs()),
                url.contains("sogou.com") ? "https://www.sogou.com/" : "https://www.bing.com/");
    }
}
