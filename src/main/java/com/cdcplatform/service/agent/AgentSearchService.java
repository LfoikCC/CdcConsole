package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 联网搜索：抓 Bing 结果页，提取标题 / 链接 / 摘要，交给调用方拼进提示词，
 * 同时随助手消息落库，前端才能显示「搜索了 N 个网页」。
 *
 * <p>不需要任何密钥。Bing 页面改版或请求失败时返回空列表，由调用方降级为普通回答。
 */
@Service
public class AgentSearchService {
    private static final Logger log = LoggerFactory.getLogger(AgentSearchService.class);
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL) // 国内访问 www.bing.com 会 302 到 cn.bing.com
            .build();
    private static final int MAX_RESULTS = 5;
    private static final String BING = "https://www.bing.com/search";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";

    /** 搜索失败一律吞掉：联网搜索是增强项，不该把对话打断。 */
    public List<SearchResult> search(String query) {
        if (query == null || query.isBlank()) return List.of();
        try {
            return parse(fetch(buildUrl(query.strip())));
        } catch (Exception e) {
            log.warn("Bing 搜索失败，本次跳过联网搜索：{}", e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage());
            return List.of();
        }
    }

    /** 便于单测：只做 URL 拼装与中文编码。 */
    static String buildUrl(String query) {
        return BING + "?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&setlang=zh-CN&cc=CN&mkt=zh-CN";
    }

    /** 便于 spy 打桩失败路径。 */
    String fetch(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("Accept", "text/html,application/xhtml+xml")
                .GET().build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) throw new IllegalStateException("Bing 返回 " + response.statusCode());
        return response.body();
    }

    /** 纯解析，不碰网络：Bing 的 class 名会变，按多个选择器依次回退。 */
    static List<SearchResult> parse(String html) {
        if (html == null || html.isBlank()) return List.of();
        Document doc = Jsoup.parse(html, BING);
        Elements items = firstNonEmpty(doc,
                "ol#b_results > li.b_algo", "li.b_algo", "div.b_algo", ".b_algo");
        if (items.isEmpty()) {
            // 最后兜底：结果列表里凡是带 h2 a 的 li 都算一条
            items = new Elements();
            for (Element li : doc.select("ol#b_results > li")) {
                if (!li.select("h2 a").isEmpty()) items.add(li);
            }
        }
        List<SearchResult> out = new ArrayList<>();
        for (Element item : items) {
            if (out.size() >= MAX_RESULTS) break;
            Element link = first(item, "h2 a", "a.tilk", "a[href^=http]");
            if (link == null) continue;
            String url = link.attr("abs:href");
            if (url.isBlank()) url = link.attr("href");
            String title = link.text().trim();
            if (title.isBlank() || url.isBlank()) continue;
            Element snippet = first(item, ".b_caption p", ".b_snippet", ".b_paractl", "p");
            String text = snippet == null ? "" : snippet.text().trim();
            out.add(new SearchResult(title, url, clip(text), host(url), ""));
        }
        return out;
    }

    private static Elements firstNonEmpty(Document doc, String... selectors) {
        for (String selector : selectors) {
            Elements found = doc.select(selector);
            if (!found.isEmpty()) return found;
        }
        return new Elements();
    }

    private static Element first(Element root, String... selectors) {
        for (String selector : selectors) {
            Element found = root.selectFirst(selector);
            if (found != null) return found;
        }
        return null;
    }

    static String clip(String value) {
        if (value == null) return "";
        return value.length() > 500 ? value.substring(0, 500) + "…" : value;
    }

    static String host(String url) {
        try { return URI.create(url).getHost().replaceFirst("^www\\.", ""); }
        catch (Exception e) { return ""; }
    }
}
