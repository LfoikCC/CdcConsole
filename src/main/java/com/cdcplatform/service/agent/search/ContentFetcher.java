package com.cdcplatform.service.agent.search;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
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
 * 抓取搜索结果的前几条正文。
 *
 * <p>只拿搜索引擎摘要时，模型常常答得含糊；补上前几篇正文后引用会具体很多。
 * 代价是多几次请求，所以：只抓可抓的、并发抓、总预算封顶、失败静默跳过。
 */
public final class ContentFetcher {

    private static final Logger log = LoggerFactory.getLogger(ContentFetcher.class);
    /** 少于这个字数基本是 JS 渲染空页或登录墙。 */
    private static final int MIN_TEXT = 200;
    private static final Set<String> BAD_EXT = Set.of(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "zip", "rar", "7z",
            "jpg", "jpeg", "png", "gif", "webp", "mp4", "mp3", "exe", "apk");
    private static final List<String> WALL_HINTS = List.of(
            "请登录后查看", "登录后继续", "安全验证", "人机验证", "访问验证", "页面不存在", "404 Not Found");
    private static final ExecutorService POOL = Executors.newVirtualThreadPerTaskExecutor();

    /** 只给前 count 条能抓的补正文，返回新列表（record 不可变）。 */
    public List<SearchResult> enrich(List<SearchResult> results, int count, int chars, Duration timeout) {
        if (results == null || results.isEmpty() || count <= 0) return results;

        List<Integer> indexes = new ArrayList<>();
        for (int i = 0; i < results.size() && indexes.size() < count; i += 1) {
            if (fetchable(results.get(i).url())) indexes.add(i);
        }
        if (indexes.isEmpty()) return results;

        Map<Integer, CompletableFuture<String>> jobs = new LinkedHashMap<>();
        for (int index : indexes) {
            String url = results.get(index).url();
            jobs.put(index, CompletableFuture.supplyAsync(() -> {
                try {
                    return extract(SearchFetcher.get(url, timeout, null), url, chars);
                } catch (Exception e) {
                    log.debug("正文抓取失败 {}：{}", url, e.getMessage());
                    return null;
                }
            }, POOL));
        }
        try {
            CompletableFuture.allOf(jobs.values().toArray(CompletableFuture[]::new))
                    .orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS).join();
        } catch (Exception e) {
            log.debug("正文抓取超出预算，用已完成的部分：{}", e.getMessage());
        }

        List<SearchResult> out = new ArrayList<>(results);
        jobs.forEach((index, job) -> {
            String text = job.getNow(null);
            if (text != null && !text.isBlank()) out.set(index, results.get(index).withContent(text));
        });
        return out;
    }

    /** 只处理普通网页：跳过搜狗跳转壳和二进制附件。 */
    static boolean fetchable(String url) {
        if (url == null) return false;
        if (!(url.startsWith("http://") || url.startsWith("https://"))) return false;
        if (url.contains("sogou.com/link?")) return false;
        String path = url.replaceAll("[?#].*$", "");
        int dot = path.lastIndexOf('.');
        return dot < 0 || !BAD_EXT.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** 纯函数，便于单测：清掉导航与脚本，挑主容器，去掉空页与登录墙。 */
    static String extract(String html, String baseUrl, int maxChars) {
        if (html == null || html.isBlank()) return null;
        Document doc = Jsoup.parse(html, baseUrl);
        doc.select("script, style, noscript, iframe, svg, form, nav, header, footer, aside, button, "
                + ".comment, .comments, .ad, .ads, .share, .related, .recommend, .breadcrumb, "
                + ".sidebar, .footer, .header, .nav").remove();

        Element main = SearchProvider.first(doc,
                "article", "main", "#content", "#article", "#main-content",
                ".article-content", ".post-content", ".content", "div#main");
        Element root = main == null ? doc.body() : main;
        if (root == null) return null;

        String text = root.text().replaceAll("\\s+", " ").trim();
        if (text.length() < MIN_TEXT) return null;
        String head = text.length() > 400 ? text.substring(0, 400) : text;
        if (text.length() < 800 && WALL_HINTS.stream().anyMatch(head::contains)) return null;
        return SearchProvider.clip(text, maxChars);
    }
}
