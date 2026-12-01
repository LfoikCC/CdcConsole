package com.cdcplatform.service.agent.search;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 搜狗解析：结果块提取、广告剔除、跳转链接补全、cite 清洗。 */
class SogouProviderTest {

    private static final String HTML = """
            <html><body>
            <div class="vrwrap">
              <h3><a href="/link?url=hedJjaC291">数据中台是什么</a></h3>
              <cite>www.example.com/news/1…›</cite>
              <div class="text-layout">数据中台是一套持续把数据变成资产的能力体系。</div>
            </div>
            <div class="vrwrap">
              <h3><a href="https://direct.example.org/page">直链结果</a></h3>
              <div class="fz-mid">这条是绝对地址。</div>
            </div>
            <div class="vrwrap">
              <h3><a href="https://ad.example.com/promo" posid="ad1">推广标题</a></h3>
              <div class="text-layout">这条是广告。</div>
            </div>
            <div class="vrwrap">
              <h3><a href="https://tagged.example.com/x">带广告标签的结果</a></h3>
              <span class="js-querytag">广告</span>
              <div class="text-layout">推广内容。</div>
            </div>
            </body></html>
            """;

    @Test
    void parsesResultBlocksAndSkipsAds() {
        List<SearchResult> results = new SogouProvider().parse(HTML);

        assertEquals(2, results.size(), "两条广告都应被剔除");
        assertEquals("数据中台是什么", results.get(0).title());
        assertEquals("https://www.sogou.com/link?url=hedJjaC291", results.get(0).url(), "相对跳转链接应补全域名");
        assertEquals("example.com", results.get(0).source(), "来源取自 cite 的主机名");
        assertTrue(results.get(0).snippet().contains("数据中台"));

        assertEquals("直链结果", results.get(1).title());
        assertEquals("https://direct.example.org/page", results.get(1).url(), "绝对链接原样保留");
        assertEquals("direct.example.org", results.get(1).source());
    }

    @Test
    void dropsBlocksWithAdMarkers() {
        String html = """
                <div class="vrwrap"><h3><a href="https://a.com" posid="ad3">A</a></h3></div>
                <div class="vrwrap"><h3><a href="https://b.com">B</a></h3><div class="ad-bottom-buttons">隐藏广告</div></div>
                <div class="vrwrap"><h3><a href="https://c.com">C</a></h3></div>
                """;
        List<SearchResult> results = new SogouProvider().parse(html);
        assertEquals(1, results.size());
        assertEquals("https://c.com", results.get(0).url());
    }

    @Test
    void cleansCiteWithPathAndEllipsis() {
        assertEquals("example.com", SogouProvider.cleanCite("www.example.com/news/1…›"));
        assertEquals("news.example.org", SogouProvider.cleanCite("news.example.org"));
        assertEquals("", SogouProvider.cleanCite("  "));
    }

    @Test
    void keepsDirectAndProtocolRelativeLinks() {
        assertEquals("https://a.com/x", SogouProvider.realUrl("https://a.com/x"));
        assertEquals("https://b.com/y", SogouProvider.realUrl("//b.com/y"));
        assertEquals("https://www.sogou.com/link?url=z", SogouProvider.realUrl("/link?url=z"));
        assertEquals("", SogouProvider.realUrl(""));
    }

    @Test
    void toleratesMissingSnippet() {
        String html = "<div class=\"vrwrap\"><h3><a href=\"https://only.example.com/a\">只有标题</a></h3>这段是块内无 class 的说明文字。</div>";
        List<SearchResult> results = new SogouProvider().parse(html);
        assertEquals(1, results.size());
        assertFalse(results.get(0).snippet().isBlank(), "没有摘要块时用整块文本兜底");
    }

    @Test
    void handlesEmptyHtml() {
        assertTrue(new SogouProvider().parse("").isEmpty());
        assertTrue(new SogouProvider().parse(null).isEmpty());
    }
}
