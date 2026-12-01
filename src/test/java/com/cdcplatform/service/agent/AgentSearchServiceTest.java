package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class AgentSearchServiceTest {

    private static final String FIXTURE = """
            <html><body><ol id="b_results">
              <li class="b_algo"><h2><a href="https://www.example.com/a?x=1">第一条结果</a></h2>
                <div class="b_caption"><p>这是第一段摘要内容。</p></div></li>
              <li class="b_algo"><h2><a href="https://news.example.org/b">第二条结果</a></h2>
                <p>这是第二段摘要内容。</p></li>
            </ol></body></html>
            """;

    @Test
    void parsesBingResultRows() {
        List<SearchResult> results = AgentSearchService.parse(FIXTURE);
        assertEquals(2, results.size());
        assertEquals("第一条结果", results.get(0).title());
        assertEquals("https://www.example.com/a?x=1", results.get(0).url());
        assertEquals("这是第一段摘要内容。", results.get(0).snippet());
        assertEquals("example.com", results.get(0).source());
        assertEquals("", results.get(0).date());
        assertEquals("news.example.org", results.get(1).source());
    }

    @Test
    void handlesEmptyAndUnrecognizedHtml() {
        assertTrue(AgentSearchService.parse("").isEmpty());
        assertTrue(AgentSearchService.parse("<html><body>没有结果</body></html>").isEmpty());
        // class 名换成 div.b_algo 时仍能解析
        String variant = "<div class='b_algo'><h2><a href='https://a.test/x'>标题</a></h2><p>摘要</p></div>";
        assertEquals("标题", AgentSearchService.parse(variant).get(0).title());
    }

    @Test
    void capsResultsAtFive() {
        StringBuilder html = new StringBuilder("<ol id='b_results'>");
        for (int i = 0; i < 8; i += 1) {
            html.append("<li class='b_algo'><h2><a href='https://a.test/").append(i)
                    .append("'>标题").append(i).append("</a></h2><p>摘要</p></li>");
        }
        html.append("</ol>");
        assertEquals(5, AgentSearchService.parse(html.toString()).size());
    }

    @Test
    void encodesChineseQuery() {
        String url = AgentSearchService.buildUrl("中文 查询");
        assertTrue(url.contains("q=%E4%B8%AD%E6%96%87+%E6%9F%A5%E8%AF%A2"));
        assertTrue(url.contains("setlang=zh-CN"));
    }

    @Test
    void fetchFailureDegradesToEmptyList() throws Exception {
        AgentSearchService service = spy(new AgentSearchService());
        doThrow(new IOException("模拟网络失败")).when(service).fetch(anyString());
        assertTrue(service.search("任意问题").isEmpty());
        assertTrue(service.search("   ").isEmpty());
    }

    // ---------- 双源合并 / 状态 / 缓存 ----------

    private static final String SOGOU_FIXTURE = """
            <html><body>
            <div class="vrwrap"><h3><a href="https://www.example.com/a?x=1">第一条结果</a></h3>
              <cite>www.example.com</cite><div class="text-layout">搜狗也返回了同一条。</div></div>
            <div class="vrwrap"><h3><a href="https://sogou-only.test/b">只有搜狗有的结果</a></h3>
              <cite>sogou-only.test</cite><div class="text-layout">第二条。</div></div>
            </body></html>
            """;

    private static AgentSearchService serviceWithoutContent() {
        com.cdcplatform.config.AgentProperties props = new com.cdcplatform.config.AgentProperties();
        props.getSearch().setFetchContent(false);   // 测试里不抓正文，避免真实出网
        return spy(new AgentSearchService(props));
    }

    @Test
    void mergesTwoProvidersAndDedupesByUrl() throws Exception {
        AgentSearchService service = serviceWithoutContent();
        doAnswer(inv -> {
            String url = inv.getArgument(0);
            return url.contains("sogou.com") ? SOGOU_FIXTURE : FIXTURE;
        }).when(service).fetch(anyString());

        var outcome = service.searchWithStatus("数据中台");

        assertEquals(com.cdcplatform.model.agent.AgentModels.SearchStatus.OK, outcome.status());
        // bing 两条 + 搜狗两条，其中 example.com/a?x=1 重复
        assertEquals(3, outcome.results().size());
        assertTrue(outcome.results().stream().anyMatch(r -> r.url().contains("sogou-only.test")));
        assertTrue(outcome.errors().isEmpty());
    }

    @Test
    void oneProviderFailsStillOk() throws Exception {
        AgentSearchService service = serviceWithoutContent();
        doAnswer(inv -> {
            String url = inv.getArgument(0);
            if (url.contains("bing.com")) throw new IOException("bing 挂了");
            return SOGOU_FIXTURE;
        }).when(service).fetch(anyString());

        var outcome = service.searchWithStatus("数据中台");

        assertEquals(com.cdcplatform.model.agent.AgentModels.SearchStatus.OK, outcome.status());
        assertEquals(2, outcome.results().size());
        assertEquals(1, outcome.errors().size());
        assertTrue(outcome.errors().get(0).startsWith("bing:"));
    }

    @Test
    void bothProvidersFailIsFailed() throws Exception {
        AgentSearchService service = serviceWithoutContent();
        doThrow(new IOException("网络不可达")).when(service).fetch(anyString());

        var outcome = service.searchWithStatus("数据中台");

        assertEquals(com.cdcplatform.model.agent.AgentModels.SearchStatus.FAILED, outcome.status());
        assertEquals(2, outcome.errors().size(), "两个源的失败原因都要保留");
        assertTrue(outcome.results().isEmpty());
    }

    @Test
    void noResultsIsEmptyNotFailed() throws Exception {
        AgentSearchService service = serviceWithoutContent();
        doAnswer(inv -> "<html><body>没有结果</body></html>").when(service).fetch(anyString());

        var outcome = service.searchWithStatus("冷门问题");

        assertEquals(com.cdcplatform.model.agent.AgentModels.SearchStatus.EMPTY, outcome.status());
        assertTrue(outcome.errors().isEmpty(), "抓到页面但没结果，不算失败");
    }

    @Test
    void cacheHitSkipsSecondFetch() throws Exception {
        AgentSearchService service = serviceWithoutContent();
        doAnswer(inv -> FIXTURE).when(service).fetch(anyString());

        var first = service.searchWithStatus("缓存测试");
        var second = service.searchWithStatus("缓存测试");

        assertFalse(first.cached());
        assertTrue(second.cached(), "第二次应命中缓存");
        verify(service, times(2)).fetch(anyString());   // 只算第一轮的两个源
    }

    @Test
    void disabledSearchReturnsDisabled() throws Exception {
        com.cdcplatform.config.AgentProperties props = new com.cdcplatform.config.AgentProperties();
        props.getSearch().setEnabled(false);
        AgentSearchService service = spy(new AgentSearchService(props));

        var outcome = service.searchWithStatus("任意问题");

        assertEquals(com.cdcplatform.model.agent.AgentModels.SearchStatus.DISABLED, outcome.status());
        verify(service, never()).fetch(anyString());
    }

    @Test
    void blankQueryReturnsEmptyWithoutFetch() throws Exception {
        AgentSearchService service = serviceWithoutContent();
        var outcome = service.searchWithStatus("   ");
        assertEquals(com.cdcplatform.model.agent.AgentModels.SearchStatus.EMPTY, outcome.status());
        verify(service, never()).fetch(anyString());
    }
}
