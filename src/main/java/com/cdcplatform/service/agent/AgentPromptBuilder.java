package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Message;
import com.cdcplatform.model.agent.AgentModels.SearchResult;
import com.cdcplatform.model.agent.AgentModels.SearchStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把会话历史裁成 OpenAI 兼容的 messages 数组。
 *
 * <p>没有上下文裁剪的话，一个长会话迟早把请求体撑到网关报错；裁剪时必须从最老的丢，
 * 且保证 system 与最后一条 user 一定在。
 */
@Component
public class AgentPromptBuilder {
    /** 单条输入上限：再长通常是误粘贴整张表，直接拒绝比让网关报 400 更清楚。 */
    private static final int MAX_SINGLE_CHARS = 32000;
    private static final String SYSTEM = """
            你是数据平台 Fluxa 的智能助手，回答简洁、直接、可执行。
            给出代码时必须使用带语言标记的三反引号围栏，例如 ```sql、```html、```js。
            HTML / CSS / JavaScript 代码会被放进沙箱预览，请给出可直接运行的完整片段。
            不要输出伪造的执行结果；不确定就说不确定。
            当前页面若有数据看板：
            - 看有哪些卡片、有哪些列：调用 get_dashboard_context（无参数）。
            - 算总数、汇总、平均、分组统计：调用 aggregate_card_data，传 cardId 与 metrics（如 {"column":"金额","agg":"SUM"}），
              必要时加 dimensions 分组、filters 筛选；它在数据库侧聚合，返回全量结果。
            - 只要看几行样例：调用 query_card_data（只返回前 20 行明细）。禁止用明细逐行相加算汇总。
            一次只调用真正需要的那个工具，不要试探或重复调用。回答时说明数据来自哪张卡片，不要编造数值。
            """;

    private final AgentProperties properties;

    public AgentPromptBuilder(AgentProperties properties) {
        this.properties = properties;
    }

    public List<Map<String, Object>> build(List<Message> history, String userContent) {
        return build(history, userContent, null, null);
    }

    public List<Map<String, Object>> build(List<Message> history, String userContent, List<SearchResult> sources) {
        return build(history, userContent, sources, null);
    }

    /**
     * 带附件时最后一条 user 的 content 是多模态数组（文本 + 图片 data URL + 文件文本），
     * 没有附件时仍是纯 String，保持既有调用与测试不变。
     */
    public List<Map<String, Object>> build(List<Message> history, String userContent,
                                           List<SearchResult> sources, List<Map<String, Object>> contentParts) {
        return build(history, userContent, sources, contentParts, null, null);
    }

    /**
     * 带搜索状态：{@code status} 为 FAILED / EMPTY 时会明确告诉模型「这次没查到资料」，
     * 避免它把「没有搜索结果」当成「没有限制」而编造链接。
     */
    public List<Map<String, Object>> build(List<Message> history, String userContent,
                                           List<SearchResult> sources, List<Map<String, Object>> contentParts,
                                           SearchStatus status, String detail) {
        if (userContent == null || userContent.isBlank()) throw new IllegalArgumentException("消息内容不能为空");
        if (userContent.length() > MAX_SINGLE_CHARS) throw new IllegalArgumentException("单条消息不能超过 32000 字");

        List<Map<String, Object>> result = new ArrayList<>();
        result.add(message("system", SYSTEM));

        String searchContext = searchBlock(sources, status, detail);
        if (searchContext != null) result.add(message("system", searchContext));

        List<Message> usable = (history == null ? List.<Message>of() : history).stream()
                .filter(item -> "DONE".equals(item.status()) && item.content() != null && !item.content().isBlank())
                .toList();
        int maxMessages = Math.max(2, properties.getMaxContextMessages());
        int from = Math.max(0, usable.size() - (maxMessages - 1));
        List<Message> kept = new ArrayList<>(usable.subList(from, usable.size()));
        kept.add(null); // 占位，最后追加本次输入

        // 搜索上下文优先保留：历史可以丢，本次检索的资料不能丢
        int searchChars = searchContext == null ? 0 : searchContext.length();
        int budget = Math.max(2000, properties.getMaxContextChars());
        while (!kept.isEmpty()) {
            int chars = searchChars + kept.stream()
                    .mapToInt(item -> item == null ? userContent.length() : item.content().length()).sum();
            if (chars <= budget || kept.size() == 1) break;
            // 从最早的对话开始丢，列表末尾的 null（当前输入）永远保留
            kept.remove(0);
        }
        for (Message item : kept) {
            if (item == null) {
                result.add(message("user", contentParts == null || contentParts.isEmpty()
                        ? (Object) userContent : contentParts));
            } else {
                result.add(message(item.role(), item.content()));
            }
        }
        return result;
    }

    /**
     * 生成搜索上下文：有结果就列资料（含正文），没结果就说明原因。
     * 返回 null 表示不追加任何消息（旧行为）。
     */
    private String searchBlock(List<SearchResult> sources, SearchStatus status, String detail) {
        boolean hasSources = sources != null && !sources.isEmpty();
        if (hasSources) {
            AgentProperties.Search config = properties.getSearch();
            StringBuilder context = new StringBuilder(
                    "以下是联网搜索到的资料（来源：Bing / 搜狗），回答时优先依据这些内容，并在正文中用 [序号] 标注引用。\n");
            int limit = Math.min(sources.size(), Math.max(1, config.getPromptSources()));
            for (int i = 0; i < limit; i += 1) {
                SearchResult source = sources.get(i);
                context.append("[").append(i + 1).append("] ").append(source.title()).append('\n')
                        .append("链接：").append(source.url()).append('\n')
                        .append("摘要：").append(source.snippet()).append('\n');
                if (source.content() != null && !source.content().isBlank()) {
                    context.append("正文：").append(source.content()).append('\n');
                }
            }
            if (sources.size() > limit) {
                context.append("（另有 ").append(sources.size() - limit).append(" 条结果未列出）\n");
            }
            return clip(context.toString(), Math.max(500, config.getPromptChars()));
        }
        if (status == SearchStatus.FAILED) {
            return "本次联网搜索失败" + (detail == null || detail.isBlank() ? "" : "（" + detail + "）")
                    + "。禁止声称已检索网页，禁止编造链接、标题或来源；请基于已有知识回答，"
                    + "并在开头用一句话告知用户本次未能联网核实。";
        }
        if (status == SearchStatus.EMPTY) {
            return "本次联网搜索没有找到相关网页。请基于已有知识回答，并说明未检索到公开资料，不要编造链接或来源。";
        }
        return null;
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        return value.length() > max ? value.substring(0, max) + "…" : value;
    }

    private static Map<String, Object> message(String role, Object content) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("role", role);
        row.put("content", content);
        return row;
    }
}
