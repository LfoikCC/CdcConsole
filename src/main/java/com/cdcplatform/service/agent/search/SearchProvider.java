package com.cdcplatform.service.agent.search;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * 一个搜索源：只负责拼 URL 和解析结果页，不做网络请求。
 *
 * <p>把 HTTP 留在 {@link SearchFetcher} 一处，解析器就能脱离网络单测；
 * 新增搜索源也只需要实现这两个方法。
 */
public interface SearchProvider {

    String name();

    String buildUrl(String query);

    List<SearchResult> parse(String html);

    // ---------- 各源共用的解析工具 ----------

    static Elements firstNonEmpty(Document doc, String... selectors) {
        for (String selector : selectors) {
            Elements found = doc.select(selector);
            if (!found.isEmpty()) return found;
        }
        return new Elements();
    }

    static Element first(Element root, String... selectors) {
        if (root == null) return null;
        for (String selector : selectors) {
            Element found = root.selectFirst(selector);
            if (found != null) return found;
        }
        return null;
    }

    static String text(Element element) {
        if (element == null) return "";
        return element.text().replaceAll("\\s+", " ").trim();
    }

    static String clip(String value, int max) {
        if (value == null) return "";
        String trimmed = value.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) + "…" : trimmed;
    }

    static String host(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host.replaceFirst("^www\\.", "").toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }
}
