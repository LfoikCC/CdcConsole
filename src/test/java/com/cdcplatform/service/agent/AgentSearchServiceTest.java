package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.SearchResult;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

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
}
