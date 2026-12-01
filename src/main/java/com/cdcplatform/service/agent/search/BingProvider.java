package com.cdcplatform.service.agent.search;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Bing 结果页解析，逻辑与原来的单源实现保持一致。 */
public final class BingProvider implements SearchProvider {

    static final String BASE = "https://www.bing.com/search";

    @Override
    public String name() { return "bing"; }

    @Override
    public String buildUrl(String query) {
        return BASE + "?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&setlang=zh-CN&cc=CN&mkt=zh-CN";
    }

    @Override
    public List<SearchResult> parse(String html) {
        if (html == null || html.isBlank()) return List.of();
        Document doc = Jsoup.parse(html, BASE);
        Elements items = SearchProvider.firstNonEmpty(doc,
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
            Element link = SearchProvider.first(item, "h2 a", "a.tilk", "a[href^=http]");
            if (link == null) continue;
            String url = link.attr("abs:href");
            if (url.isBlank()) url = link.attr("href");
            String title = link.text().trim();
            if (title.isBlank() || url.isBlank()) continue;
            Element snippet = SearchProvider.first(item, ".b_caption p", ".b_snippet", ".b_paractl", "p");
            out.add(new SearchResult(title, url, SearchProvider.clip(SearchProvider.text(snippet), 500),
                    SearchProvider.host(url), ""));
        }
        return out;
    }
}
