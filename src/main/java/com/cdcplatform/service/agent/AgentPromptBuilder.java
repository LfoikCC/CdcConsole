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
            你是数据平台 Fluxa 的智能助手，默认用简体中文回答，简洁、直接、可执行。
            只有用户明确用英文提问时才用英文回答。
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

    /** 有看板写权限时追加：教模型怎么生成卡片提案。 */
    public static final String DASHBOARD_BLOCK = """
            当前你可以帮用户设计数据看板。规则：
            0. 你的交付物是**提案**，不是文字方案。用户说「设计一版看板」「做几张图」「搭个看板」「优化这个看板」时，
               必须调用工具生成提案（propose_add_card / propose_create_dashboard），让用户能一键确认执行。
               只输出一段设计说明就结束，是不合格的回答。
            1. 先判断该改哪个看板：
               - 已经在某个看板的编辑页时（工具描述里会说明），默认把卡片加到**当前这个看板**，用 propose_add_card。
                 用户说「设计一版看板」「做几张图」「这个看板要怎么改」都属于这一类，不要新建看板。
               - 只有当用户明确说「新建看板」「另建一个看板」「不要动当前看板」，或当前根本没打开看板时，
                 才用 propose_create_dashboard 新建。
            2. 生成卡片前，先用 describe_dataset 查字段（展示名、类型、维度/度量、推荐聚合），不要凭猜列名。
            3. 用 preview_dashboard_card 试算，确认字段和聚合正确、能出数。
               只挑 1-2 张有代表性的卡片试算即可，**不要每张都试算**——既慢，又会把工具轮次耗光，
               导致后面的卡片根本来不及生成。
               如果试算结果只有 1 行，多半是这个维度整列只有一个取值（没有区分度）：
               换一个有区分度的维度重试；实在找不到，就直接说明该数据集不适合按维度拆图，
               改用指标卡或表格，不要硬凑一张只有一根柱子的图。
            4. 用 propose_add_card 或 propose_update_card 生成提案。提案只是方案，不会立即保存；
               必须让用户点击「确认执行」才生效。不要声称已经添加或保存。
            5. 卡片类型与约束：kpi 需 1 个度量；pie/funnel 需 1 维度+1 度量；bar/hbar/stack/line/area/combo
               需 1 维度+1~4 度量；scatter 需 1 维度+2 度量；table 1~50 个字段。
            6. config 结构：dimensions[{column,alias}]、metrics[{column,agg,alias}]（agg 取 SUM/COUNT/
               COUNT_DISTINCT/AVG/MIN/MAX）、filters[{column,op,value}]、sort{by,index,dir}。
            7. **不要用 limit 限制行数**。LIMIT 会把分组结果直接截断：图上少几组、合计对不上，
               用户看到的就是"数据错了"。数据量控制交给看板筛选器，不要写死在卡片里。
            8. **每次都要生成看板筛选器 dashboardFilters**，挑 2-4 个关键字段（日期、工厂、仓库、物料组）：
               - 日期用 {"type":"date","column":"ZRQ","name":"日期"}，from/to 留空；
               - 维度用 {"type":"select","column":"WERKS","name":"工厂"}，values 留空；
               - 每项都要带 datasetId。值留空 = 默认不过滤，数据保持全量，用户自己在页面顶部选。
               - **卡片 config.filters 里不要写日期条件**（尤其别写 "=" 某一天，会把整表筛成当天那几行）。
                 只有确实要固定排除的条件（比如排除作废单据）才写进卡片。
            9. 卡片位置不用你算，系统会自动排布，不要传 layout；明细表会自动占满整行。
            10. 一次最多新增 8 张卡片。卡片多时优先把核心指标（kpi）放前面。
            """;

    /** 有 ETL 写权限时追加：教模型怎么生成数据流提案。 */
    public static final String DEV_BLOCK = """
            当前你可以帮用户生成或修改数据开发（ETL）数据流。规则：
            1. 先 list_connections 拿 sourceId / targetId；修改现有流先 list_flows 找 flowId，再 get_flow 读原图。
            2. 图定义 {nodes:[{id,type,x,y,name,config}],edges:[{from,to}]}。
               节点类型 7 种：DB_INPUT、SQL_INPUT、OPERATOR、DB_OUTPUT、DATASET_INPUT、DATASET_OUTPUT、SUB_FLOW。
            3. 入度：输入类（DB_INPUT/SQL_INPUT/DATASET_INPUT）为 0；UNION/JOIN 恰好 2（edges 里先出现的是左表）；
               其余恰好 1；SUB_FLOW 为 0 或 1。必须至少一个输出节点（DB_OUTPUT/DATASET_OUTPUT/SUB_FLOW）。
               禁止自环、重复边、环。
            4. OPERATOR 的 config.operator 取以下之一：
               PROJECT{items[]}、FILTER{conditions[{column,op,value}]}、SORT{keys[{column,direction}]}、
               DEDUP{keys[]}、AGGREGATE{groupBy[],aggregates[{column,function,alias}]}、
               CALCULATE{fields[{name,type,expr}]}、REPLACE_VALUE{rules[]}、REPLACE_NULL{fills[]}、
               MERGE_COLUMNS{columns[],alias}、UNION{mode}、JOIN{joinType,keys[{left,right}]}、
               PIVOT{pivotColumn,valueColumn,values[]}、UNPIVOT{columns[]}、
               SQL{sql}（必须含 {{input}}、不能含分号、必须是 SELECT/WITH）。
            5. DB_INPUT 需 sourceId + table（或 sql）；DB_OUTPUT 需 targetId + table + mode（OVERWRITE/APPEND/UPSERT），
               UPSERT 需 keyColumns；DATASET_INPUT/OUTPUT 需 datasetId。
            6. 生成后必须调 validate_flow_graph，valid=true 才能 propose_create_flow / propose_update_flow。
               提案只是方案，用户确认后才落库；不要声称已保存或已运行。
            """;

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
        return build(history, userContent, sources, contentParts, status, detail, null);
    }

    /**
     * 带模型上下文窗口的构建：超预算时优先把早期消息压成摘要，而不是整条丢掉。
     *
     * <p>搜索资料和最近几轮对话始终完整保留；更早的内容先尝试摘要，实在放不下才丢。
     */
    public List<Map<String, Object>> build(List<Message> history, String userContent,
                                           List<SearchResult> sources, List<Map<String, Object>> contentParts,
                                           SearchStatus status, String detail, String contextWindow) {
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
        List<Message> recent = new ArrayList<>(usable.subList(from, usable.size()));

        // 搜索上下文优先保留：历史可以压缩，本次检索的资料不能丢
        int searchChars = searchContext == null ? 0 : searchContext.length();
        int budget = contextBudget(contextWindow, searchChars, userContent.length());
        List<Object> kept = compactHistory(recent, userContent, searchChars, budget);

        for (Object item : kept) {
            if (item == null) {
                result.add(message("user", contentParts == null || contentParts.isEmpty()
                        ? (Object) userContent : contentParts));
            } else if (item instanceof Message message) {
                result.add(message(message.role(), message.content()));
            } else {
                result.add(message("user", String.valueOf(item)));
            }
        }
        return result;
    }

    /**
     * 按预算压缩历史：早期消息先试着摘要，放不下才丢弃；最近 4 轮始终完整。
     * 返回的元素是 Message / 摘要字符串 / null（当前输入占位）。
     */
    private List<Object> compactHistory(List<Message> recent, String userContent,
                                        int searchChars, int budget) {
        List<Object> out = new ArrayList<>();
        int keepRecent = Math.min(4, recent.size());
        int split = recent.size() - keepRecent;
        int used = searchChars + userContent.length();

        for (int i = 0; i < split; i += 1) {
            Message item = recent.get(i);
            String full = item.content();
            if (used + full.length() <= budget) {
                out.add(item);
                used += full.length();
                continue;
            }
            String shortVersion = compact(item);
            if (used + shortVersion.length() <= budget) {
                out.add(shortVersion);
                used += shortVersion.length();
            }
            // 连摘要都放不下：丢掉这条，保留后面的
        }
        for (int i = split; i < recent.size(); i += 1) out.add(recent.get(i));
        out.add(null); // 当前输入
        return out;
    }

    /** 早期消息的摘要：保留角色和开头，明确标注已压缩，避免模型把它们当成全文。 */
    private static String compact(Message item) {
        String text = item.content() == null ? "" : item.content().replace('\n', ' ');
        String head = text.length() <= 160 ? text : text.substring(0, 160);
        return "[" + item.role() + " 早期消息，已压缩] " + head
                + (text.length() > 160 ? "…" : "");
    }

    /**
     * 把模型配置的上下文窗口换算成历史对话的字符预算。
     * 中文为主，按 1 token≈2 字符粗估，再留 40% 给工具定义、系统提示和当前输入。
     */
    private int contextBudget(String contextWindow, int searchChars, int userChars) {
        int fallback = Math.max(2000, properties.getMaxContextChars());
        Integer tokens = parseTokens(contextWindow);
        if (tokens == null) return Math.max(2000, fallback - searchChars - userChars);
        int chars = (int) (tokens * 2L * 0.6);
        return Math.max(2000, Math.min(chars - searchChars - userChars, 200_000));
    }

    /** 支持 128000 / 128k / 1m / auto（auto 表示沿用系统默认）。 */
    private static Integer parseTokens(String value) {
        if (value == null) return null;
        String text = value.trim().toLowerCase();
        if (text.isEmpty() || "auto".equals(text)) return null;
        try {
            if (text.endsWith("k")) return Integer.parseInt(text.substring(0, text.length() - 1).trim()) * 1000;
            if (text.endsWith("m")) return Integer.parseInt(text.substring(0, text.length() - 1).trim()) * 1_000_000;
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return null;
        }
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
