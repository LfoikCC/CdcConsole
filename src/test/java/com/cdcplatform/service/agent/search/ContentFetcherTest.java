package com.cdcplatform.service.agent.search;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 正文抓取：清噪、挑主容器、拒绝空页与登录墙、截断。 */
class ContentFetcherTest {

    @Test
    void extractsMainContentAndStripsChrome() {
        String html = """
                <html><body>
                <nav>首页 产品 关于我们</nav>
                <script>var x = 1;</script>
                <article>
                  <h1>数据中台建设指南</h1>
                  <p>数据中台的核心是把分散在各业务系统的数据统一采集、治理后对外提供复用能力。</p>
                  <p>建设路径通常分为数据汇聚、数据治理、数据服务三个阶段，每个阶段都要有明确的度量指标。</p>
  <p>数据汇聚阶段要解决多源异构数据的接入问题，包括结构化数据库、日志、接口和文件；数据治理阶段要完成标准、质量、元数据和安全四件事；数据服务阶段则通过统一查询网关把治理后的数据以接口或数据集的形式提供给业务方复用。</p>
  <p>三个阶段的落地顺序不必严格串行，但度量指标必须先行，否则很容易做成一个只有报表没有资产的平台。</p>
                  <div class="comment">评论区内容不应该出现</div>
                </article>
                <footer>版权所有</footer>
                </body></html>
                """;
        String text = ContentFetcher.extract(html, "https://example.com/a", 1500);

        assertTrue(text != null && text.contains("数据中台"));
        assertTrue(text.contains("三个阶段"));
        assertFalse(text.contains("评论区"), "评论区应被清掉");
        assertFalse(text.contains("var x = 1"), "脚本应被清掉");
        assertFalse(text.contains("版权所有"), "页脚应被清掉");
    }

    @Test
    void rejectsTinyOrWallPages() {
        assertNull(ContentFetcher.extract("<html><body><p>太短</p></body></html>", "https://a.com", 1500),
                "少于 200 字视为 JS 空页");
        String wall = "<html><body><article>" + "请登录后查看完整内容。".repeat(30) + "</article></body></html>";
        assertNull(ContentFetcher.extract(wall, "https://a.com", 1500), "登录墙应被拒绝");
    }

    @Test
    void truncatesToLimit() {
        String body = "<html><body><article><p>" + "内容".repeat(2000) + "</p></article></body></html>";
        String text = ContentFetcher.extract(body, "https://a.com", 1500);
        assertTrue(text != null && text.length() <= 1501, "应按上限截断并带省略号");
    }

    @Test
    void skipsBinaryAndSogouRedirect() {
        assertFalse(ContentFetcher.fetchable("https://a.com/doc.pdf"));
        assertFalse(ContentFetcher.fetchable("https://www.sogou.com/link?url=abc"));
        assertFalse(ContentFetcher.fetchable("ftp://a.com/x"));
        assertTrue(ContentFetcher.fetchable("https://a.com/article/1"));
        assertTrue(ContentFetcher.fetchable("https://a.com/page?id=1"));
    }

    @Test
    void enrichKeepsListWhenNothingFetchable() {
        ContentFetcher fetcher = new ContentFetcher();
        var rows = java.util.List.of(
                new com.cdcplatform.model.agent.AgentModels.SearchResult("t", "https://a.com/x.pdf", "s", "a.com", ""));
        var out = fetcher.enrich(rows, 3, 1500, java.time.Duration.ofMillis(50));
        assertEquals(rows, out, "全是不可抓链接时应原样返回");
    }

    @Test
    void handlesNullHtml() {
        assertNull(ContentFetcher.extract(null, "https://a.com", 1500));
        assertNull(ContentFetcher.extract("", "https://a.com", 1500));
    }
}
