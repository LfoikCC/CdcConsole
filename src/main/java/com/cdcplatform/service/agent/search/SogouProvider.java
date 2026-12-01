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
import java.util.Locale;

/**
 * 搜狗结果页解析。
 *
 * <p>搜狗的广告由 JS 异步渲染，静态页里仍会留下标记：带「广告」的 querytag、
 * {@code posid="ad*"} 的链接、右侧 {@code .rb} 区块。这些必须在解析前剔掉，
 * 否则模型会把推广内容当成资料引用。
 *
 * <p>链接多为 {@code /link?url=...} 跳转壳，服务端不还原（还原要额外 GET 一次且易触发风控），
 * 保留跳转地址供浏览器打开，展示用的域名从 {@code <cite>} 取。
 */
public final class SogouProvider implements SearchProvider {

    static final String BASE = "https://www.sogou.com/web";
    private static final int MAX_RESULTS = 10;

    @Override
    public String name() { return "sogou"; }

    @Override
    public String buildUrl(String query) {
        // 搜狗的参数名是 query，且必须带 ie=utf8，否则中文会乱码
        return BASE + "?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&ie=utf8";
    }

    @Override
    public List<SearchResult> parse(String html) {
        if (html == null || html.isBlank()) return List.of();
        Document doc = Jsoup.parse(html, BASE);
        // 注意：不能在这里预先 remove 广告标记，否则 isAd() 就再也看不到它们了。
        // 右侧广告区 .rb 的 class 不含 vrwrap，本来就不会被当成结果块选中。

        Elements blocks = SearchProvider.firstNonEmpty(doc, "div.vrwrap", "div.result", "div.results > div");
        List<SearchResult> out = new ArrayList<>();
        for (Element block : blocks) {
            if (out.size() >= MAX_RESULTS) break;
            if (isAd(block)) continue;

            Element link = SearchProvider.first(block, "h3 a", "a.tit", "h3 > a[href]");
            if (link == null) continue;
            String title = link.text().trim();
            String url = realUrl(link.attr("href"));
            if (title.isBlank() || url.isBlank()) continue;

            String cite = cleanCite(SearchProvider.text(block.selectFirst("cite, .citeurl, span.g")));
            String source = cite.isEmpty() ? SearchProvider.host(url) : cite;

            Element snippetEl = SearchProvider.first(block,
                    ".star-wiki", ".fz-mid", ".str-text-info", ".space-txt", ".text-layout", "p");
            String snippet = SearchProvider.text(snippetEl);
            if (snippet.isBlank()) {
                // 兜底：整块文本去掉标题和域名，总比空着强
                snippet = SearchProvider.text(block).replace(title, "").replace(cite, "").trim();
            }
            String date = SearchProvider.text(SearchProvider.first(block, ".cite-date", ".news-date", ".time"));

            out.add(new SearchResult(title, url, SearchProvider.clip(snippet, 500), source,
                    SearchProvider.clip(date, 40), null));
        }
        return out;
    }

    /** 四类广告标识任一命中就丢弃。 */
    static boolean isAd(Element block) {
        Element tag = block.selectFirst("span.js-querytag, span.tag-latest-new");
        if (tag != null && tag.text().contains("广告")) return true;
        if (block.selectFirst(".ad-bottom-buttons, .rb, .ad-tag, .ec_ad_result") != null) return true;
        for (Element a : block.select("a[posid]")) {
            if (a.attr("posid").toLowerCase(Locale.ROOT).startsWith("ad")) return true;
        }
        // 有的广告块只是纯文本以「广告」开头
        return SearchProvider.text(block).startsWith("广告");
    }

    /** 相对跳转链接补全协议和域名，绝对链接原样返回。 */
    static String realUrl(String href) {
        if (href == null || href.isBlank()) return "";
        String value = href.trim();
        if (value.startsWith("http://") || value.startsWith("https://")) return value;
        if (value.startsWith("//")) return "https:" + value;
        if (value.startsWith("/")) return "https://www.sogou.com" + value;
        return value;
    }

    /** cite 形如 "www.example.com/path…›" 或 "example.com"，只留主机名。 */
    static String cleanCite(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String value = raw.replace("›", "").replace("…", "").replace("...", "").trim();
        int slash = value.indexOf('/');
        String host = slash > 0 ? value.substring(0, slash) : value;
        return host.replaceFirst("^www\\.", "").toLowerCase(Locale.ROOT);
    }
}
