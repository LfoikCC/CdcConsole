package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentModels.Config;
import com.cdcplatform.model.agent.AgentModels.Conversation;
import com.cdcplatform.model.agent.AgentModels.Message;
import com.cdcplatform.repository.AgentRepository;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * 智能体对话编排：校验 → 落库 → 异步生成 → 结果一次性写回。
 *
 * <p>生成放在虚拟线程里，HTTP 请求只负责建消息和返回 id；真正的 token 走 SSE GET 推送。
 */
@Service
public class AgentChatService {
    private static final Logger log = LoggerFactory.getLogger(AgentChatService.class);
    private final AgentRepository repo;
    private final AgentPromptBuilder prompts;
    private final AgentModelClient client;
    private final AgentStreamRegistry registry;
    private final AgentSearchService search;
    private final AgentAttachmentService attachments;
    private final AgentToolRegistry tools;
    private final AgentMcpContextStore mcpContexts;
    private final AgentProperties properties;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final Set<Long> cancelled = ConcurrentHashMap.newKeySet();
    /** 共享的虚拟线程池：每条消息 new 一个 executor 会泄漏线程factory。 */
    private static final java.util.concurrent.ExecutorService GENERATORS =
            Executors.newVirtualThreadPerTaskExecutor();

    public AgentChatService(AgentRepository repo, AgentPromptBuilder prompts,
                            AgentModelClient client, AgentStreamRegistry registry,
                            AgentSearchService search, AgentAttachmentService attachments,
                            AgentToolRegistry tools, AgentMcpContextStore mcpContexts,
                            AgentProperties properties,
                            com.fasterxml.jackson.databind.ObjectMapper json) {
        this.repo = repo;
        this.prompts = prompts;
        this.client = client;
        this.registry = registry;
        this.search = search;
        this.attachments = attachments;
        this.tools = tools;
        this.mcpContexts = mcpContexts;
        this.properties = properties;
        this.json = json;
    }

    @PostConstruct
    public void init() {
        repo.markStaleStreamingFailed();
    }

    public record SentMessage(long conversationId, long userMessageId, long assistantId,
                              boolean searchUnavailable,
                              com.cdcplatform.model.agent.AgentModels.SearchStatus searchStatus) {
        public SentMessage(long conversationId, long userMessageId, long assistantId,
                           boolean searchUnavailable) {
            this(conversationId, userMessageId, assistantId, searchUnavailable, null);
        }
    }

    public SentMessage send(long ownerId, long conversationId, String content, boolean useSearch,
                            List<Long> attachmentIds) {
        return send(ownerId, conversationId, content, useSearch, attachmentIds, null);
    }

    public SentMessage send(long ownerId, long conversationId, String content, boolean useSearch,
                            List<Long> attachmentIds, AgentToolRegistry.AgentContext ctx) {
        Conversation conversation = requireConversation(conversationId, ownerId);
        if ((content == null || content.isBlank()) && (attachmentIds == null || attachmentIds.isEmpty())) {
            throw new IllegalArgumentException("消息内容不能为空");
        }
        String text = content == null ? "" : content;
        Config config = repo.config();
        requireConfigured(config);
        if (repo.hasStreaming(conversationId)) throw new IllegalStateException("当前会话还有一条回复正在生成");

        // 联网搜索改为 MCP 工具：不再在发送时强制预搜，而是把「允许搜索」交给模型按需决定。
        // 搜索结果在 generate() 结束后从 MCP 上下文收集落库。
        List<com.cdcplatform.model.agent.AgentModels.SearchResult> sources = null;
        com.cdcplatform.model.agent.AgentModels.SearchStatus searchStatus = null;
        String searchDetail = null;

        // 附件拼成多模态 content；图片走 data URL，文本类抽内容
        List<Map<String, Object>> parts = attachments.contentParts(text, attachmentIds, ownerId);

        List<Message> history = repo.messages(conversationId);
        String title = conversation.title();
        if ("新对话".equals(title)) {
            String fresh = Arrays.stream(text.strip().split("\\s+"))
                    .filter(part -> !part.isBlank()).reduce((a, b) -> a + " " + b).orElse("");
            title = fresh.length() > 40 ? fresh.substring(0, 40) + "…" : fresh;
        }
        repo.titleIfEmpty(conversationId, title.isBlank() ? "新对话" : title);

        long userId = repo.nextId();
        long assistantId = repo.nextId();
        String displayContent = text.isBlank() && attachmentIds != null && !attachmentIds.isEmpty()
                ? "[附件消息]" : text;
        repo.insertMessage(userId, conversationId, "user", displayContent, "DONE", null);
        if (attachmentIds != null && !attachmentIds.isEmpty()) {
            List<com.cdcplatform.model.agent.AgentModels.Attachment> metas = new ArrayList<>();
            for (Long id : attachmentIds) {
                if (id == null) continue;
                repo.attachment(id, ownerId).ifPresent(metas::add);
            }
            try { repo.saveAttachments(userId, json.writeValueAsString(metas)); }
            catch (Exception ignored) { /* 存不下来不影响对话本身 */ }
        }
        repo.insertMessage(assistantId, conversationId, "assistant", "", "STREAMING", config.model());
        // 把「是否允许联网搜索」和消息 ID 注入上下文：MCP 工具据此提供 web_search，
        // 搜索结果按 assistantId 收集，生成结束后落库展示。
        if (ctx == null) {
            ctx = new AgentToolRegistry.AgentContext(ownerId, null, null, useSearch, assistantId,
                    conversationId, null, null, null);
        } else {
            ctx = ctx.withAssistant(assistantId);
            if (useSearch && !ctx.allowSearch()) {
                ctx = new AgentToolRegistry.AgentContext(ctx.ownerId(), ctx.dashboardId(),
                        ctx.mode(), true, assistantId, ctx.conversationId(), ctx.role(), ctx.username(),
                        ctx.flowId());
            }
        }
        cancelled.remove(assistantId);
        generate(assistantId, conversationId, history, text.isBlank() ? "请查看我发送的附件" : text,
                config, sources, parts, ctx, searchStatus, searchDetail);
        return new SentMessage(conversationId, userId, assistantId, false, searchStatus);
    }

    public long regenerate(long ownerId, long assistantId, String role, String username) {
        Message old = requireMessage(assistantId, ownerId);
        if (!"assistant".equals(old.role())) throw new IllegalArgumentException("只能重生成助手消息");
        Config config = repo.config();
        requireConfigured(config);
        List<Message> history = repo.messages(old.conversationId()).stream()
                .filter(item -> item.id() < assistantId).toList();
        Message lastUser = history.stream().filter(item -> "user".equals(item.role()))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new IllegalArgumentException("找不到可重生成的用户消息"));
        if (repo.hasStreaming(old.conversationId())) throw new IllegalStateException("当前会话还有一条回复正在生成");

        // 重生成沿用上一条的搜索结果，不重复抓取
        List<com.cdcplatform.model.agent.AgentModels.SearchResult> sources = null;
        com.cdcplatform.model.agent.AgentModels.SearchStatus searchStatus = null;
        String searchDetail = null;
        if (old.searchJson() != null && !old.searchJson().isBlank()) {
            try {
                com.cdcplatform.model.agent.AgentModels.SearchPayload payload = json.readValue(old.searchJson(),
                        com.cdcplatform.model.agent.AgentModels.SearchPayload.class);
                sources = payload.results();
                // 旧数据没有 status 字段：有结果就按 OK 处理，行为与改造前一致
                searchStatus = payload.status() == null
                        ? (sources == null || sources.isEmpty() ? null
                            : com.cdcplatform.model.agent.AgentModels.SearchStatus.OK)
                        : com.cdcplatform.model.agent.AgentModels.SearchStatus.valueOf(payload.status());
            } catch (Exception ignored) { }
        }
        long newId = repo.nextId();
        repo.insertMessage(newId, old.conversationId(), "assistant", "", "STREAMING", config.model());
        if (sources != null) repo.saveSearch(newId, old.searchJson());
        // 从落库的页面上下文还原看板/模式/搜索开关；角色用当前会话重取，权限降级立即生效
        Long dashboardId = null;
        Long flowId = null;
        String mode = null;
        boolean allowSearch = false;
        if (old.contextJson() != null && !old.contextJson().isBlank()) {
            try {
                JsonNode saved = json.readTree(old.contextJson());
                if (saved.hasNonNull("dashboardId")) dashboardId = saved.get("dashboardId").asLong();
                if (saved.hasNonNull("flowId")) flowId = saved.get("flowId").asLong();
                if (saved.hasNonNull("mode")) mode = saved.get("mode").asText();
                allowSearch = saved.path("allowSearch").asBoolean(false);
            } catch (Exception ignored) { }
        }
        AgentToolRegistry.AgentContext ctx = new AgentToolRegistry.AgentContext(
                ownerId, dashboardId, mode, allowSearch, 0L, old.conversationId(), role, username, flowId)
                .withAssistant(newId);
        cancelled.remove(newId);
        generate(newId, old.conversationId(), history, lastUser.content(), config, sources, null, ctx,
                searchStatus, searchDetail);
        return newId;
    }

    public void stop(long ownerId, long messageId) {
        Message message = requireMessage(messageId, ownerId);
        if (!"STREAMING".equals(message.status())) return;
        cancelled.add(messageId);
    }

    /**
     * 追加一条 system 提示，位置放在所有 system 之后、对话之前。
     *
     * <p>直接 append 会落到最后一条 user 后面：OpenAI 兼容接口大多能容忍，
     * 但部分模型（尤其小模型/免费网关）遇到这种顺序会直接返回空内容。
     */
    private static void addSystemPrompt(List<Map<String, Object>> messages, String content) {
        int index = 0;
        while (index < messages.size() && "system".equals(messages.get(index).get("role"))) {
            index += 1;
        }
        messages.add(index, Map.of("role", "system", "content", content));
    }

    /**
     * 把前端技术栈直接写进最后一条用户消息。
     *
     * <p>只加 system 时，窗口小的免费模型经常忽略技术栈、反问「用 Vue 还是 React」。
     * 紧贴问题的提示更容易被采纳，所以再内联一份；内容很短，不会挤占上下文。
     */
    private static void inlineFrontendHint(List<Map<String, Object>> messages, String userContent) {
        if (messages.isEmpty()) return;
        int last = messages.size() - 1;
        Map<String, Object> tail = messages.get(last);
        if (!"user".equals(tail.get("role"))) return;
        Object content = tail.get("content");
        // 只有纯文本才内联；多模态数组保持原样，避免破坏附件结构
        if (!(content instanceof String text)) return;
        if (text.contains("【技术栈】")) return;   // 幂等：重试时不重复追加
        String hint = "\n\n【技术栈】本项目固定为 Vue 3 <script setup> + Element Plus + Pinia + vue-router + "
                + "ECharts + lucide-vue-next，样式用 src/styles.css 的 CSS 变量。"
                + "请直接按此技术栈产出可运行的 .vue 单文件组件，不要反问用 Vue 还是 React。";
        Map<String, Object> replaced = new LinkedHashMap<>(tail);
        replaced.put("content", text + hint);
        messages.set(last, replaced);
    }

    /**
     * 判断这条输入是不是在要前端页面/组件。
     *
     * <p>命中后追加 {@link AgentPromptBuilder#FRONTEND_BLOCK}，避免模型在开放式请求下反问技术栈。
     * 只看用户这句话，不猜历史，避免长会话里一直挂着这条约束。
     */
    static boolean looksLikeFrontendRequest(String content) {
        if (content == null || content.isBlank()) return false;
        String text = content.toLowerCase();
        String[] keywords = {
                "前端", "页面", "界面", "组件", "布局", "原型", "ui", "vue", "react",
                "样式", "交互", "设计一版", "做个页面", "写个页面", "改这个页面"
        };
        for (String keyword : keywords) {
            if (text.contains(keyword)) return true;
        }
        return false;
    }

    /** 网关偶发空流：既没正文、没思考，也没有工具调用。 */
    private static boolean isEmptyStream(OpenAiCompatibleClient.StreamResult result) {
        return result != null
                && (result.content() == null || result.content().isEmpty())
                && (result.reasoning() == null || result.reasoning().isEmpty())
                && (result.toolCalls() == null || result.toolCalls().isEmpty());
    }

    private void generate(long assistantId, long conversationId, List<Message> history,
                          String userContent, Config config,
                          List<com.cdcplatform.model.agent.AgentModels.SearchResult> sources,
                          List<Map<String, Object>> contentParts,
                          AgentToolRegistry.AgentContext ctx,
                          com.cdcplatform.model.agent.AgentModels.SearchStatus searchStatus,
                          String searchDetail) {
        registry.begin(assistantId);
        GENERATORS.submit(() -> {
            StringBuilder buffer = new StringBuilder();
            StringBuilder reasoning = new StringBuilder();
            // HTTP 通道的工具调用事件，结束时落库；CLI 通道的工具在子进程内，靠提案表回溯
            List<Map<String, Object>> toolLog = new ArrayList<>();
            try {
                var messages = prompts.build(history, userContent, sources, contentParts,
                        searchStatus, searchDetail, config.contextWindow());
                if (ctx != null && ctx.canCreateDashboard()) {
                    addSystemPrompt(messages, AgentPromptBuilder.DASHBOARD_BLOCK);
                    // 模型不知道真实日期，写时间范围筛选时会瞎编年份，这里直接告诉它
                    addSystemPrompt(messages, "今天是 " + java.time.LocalDate.now()
                            + "。写日期筛选时按这个日期推算，例如最近 90 天、本月、今年。");
                    if (ctx.hasDashboard()) {
                        // 有看板上下文时把 ID 摆到提示词里，避免模型把「设计一版看板」理解成新建
                        addSystemPrompt(messages, "当前打开的是看板 ID " + ctx.dashboardId()
                                + "。除非用户明确要求新建一个独立看板，否则所有卡片都加到它上面。");
                    }
                }
                if (ctx != null && ctx.canWriteDev()) {
                    addSystemPrompt(messages, AgentPromptBuilder.DEV_BLOCK);
                    if (ctx.hasFlow()) {
                        // 用户在 ETL 编辑页提问时，直接把「正在编辑哪条流」告诉模型，
                        // 否则它会反问 flowId，或者去 list_flows 里猜一个同名流。
                        addSystemPrompt(messages, "用户当前正在数据流编辑页，打开的是数据流 ID "
                                + ctx.flowId() + "。涉及「这个流」「当前流」时指的就是它："
                                + "先调 get_flow 读最新图定义再回答或修改，不要凭记忆；"
                                + "修改一律用 propose_update_flow 产出待确认方案。");
                    }
                }
                // 用户在要前端页面/组件时补一条硬约束：否则模型会反问「用 Vue 还是 React」
                if (looksLikeFrontendRequest(userContent)) {
                    addSystemPrompt(messages, AgentPromptBuilder.FRONTEND_BLOCK);
                    // 小模型对长 system 的遵从度低，把技术栈直接内联进本次提问，紧贴问题更容易被采信
                    inlineFrontendHint(messages, userContent);
                }
                var specs = tools.specs(ctx);
                // CLI 通道：ctx 通过一次性 token 传给 MCP 端点；工具闭环在 CLI 进程内完成。
                // HTTP 通道：仍走下面的 function calling 循环。
                java.util.function.Consumer<String> onDelta = text -> {
                    if (cancelled.contains(assistantId)) throw new StopGeneration();
                    buffer.append(text);
                    registry.delta(assistantId, text);
                };
                java.util.function.Consumer<String> onReason = text -> {
                    if (cancelled.contains(assistantId)) throw new StopGeneration();
                    reasoning.append(text);
                    registry.reason(assistantId, text);
                };
                OpenAiCompatibleClient.StreamResult result =
                        client.stream(config, messages, onDelta, onReason, specs, ctx);
                if (isEmptyStream(result)) {
                    // 网关偶尔只回一个 [DONE]、什么内容都没有；模型本身没问题，重试一次即可
                    log.warn("模型返回空内容，自动重试一次 assistantId={} model={}", assistantId, config.model());
                    result = client.stream(config, messages, onDelta, onReason, specs, ctx);
                }

                // function calling 闭环：模型要查数据 → 本地执行工具 → role:tool 回灌 → 再生成
                Map<String, Integer> repeats = new java.util.HashMap<>();
                for (int round = 0; round < properties.getMaxToolRounds() && !result.toolCalls().isEmpty(); round += 1) {
                    if (cancelled.contains(assistantId)) throw new StopGeneration();
                    Map<String, Object> assistantWithTools = new LinkedHashMap<>();
                    assistantWithTools.put("role", "assistant");
                    assistantWithTools.put("content", result.content() == null ? "" : result.content());
                    List<Map<String, Object>> calls = new ArrayList<>();
                    for (var call : result.toolCalls()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", call.id());
                        item.put("type", "function");
                        Map<String, Object> fn = new LinkedHashMap<>();
                        fn.put("name", call.name());
                        fn.put("arguments", call.arguments());
                        item.put("function", fn);
                        calls.add(item);
                    }
                    assistantWithTools.put("tool_calls", calls);
                    messages.add(assistantWithTools);

                    for (var call : result.toolCalls()) {
                        if (cancelled.contains(assistantId)) throw new StopGeneration();
                        JsonNode args;
                        try { args = json.readTree(call.arguments() == null ? "{}" : call.arguments()); }
                        catch (Exception e) { args = json.createObjectNode(); }
                        String key = call.name() + ":" + args;
                        int times = repeats.merge(key, 1, Integer::sum);
                        Map<String, Object> start = new LinkedHashMap<>();
                        start.put("name", call.name());
                        start.put("args", args);
                        start.put("status", "start");
                        registry.tool(assistantId, start);
                        toolLog.add(start);
                        // 只对只读工具做重复调用防抖：写提案「再建一张同样的卡」是合法需求
                        boolean readTool = AgentToolRegistry.kindOf(call.name())
                                == AgentToolRegistry.ToolKind.READ;
                        var outcome = (readTool && times > 2)
                                ? new AgentToolRegistry.ToolResult("{\"error\":\"同一查询重复调用过多\"}", 0, "重复调用")
                                : tools.execute(call.name(), args, ctx);
                        // HTTP 通道的 web_search 也收集进 store，统一由 finally 落库展示来源
                        if ("web_search".equals(call.name()) && outcome.error() == null) {
                            try {
                                JsonNode parsed = json.readTree(outcome.content());
                                List<com.cdcplatform.model.agent.AgentModels.SearchResult> collected = new ArrayList<>();
                                for (JsonNode item : parsed.path("results")) {
                                    collected.add(new com.cdcplatform.model.agent.AgentModels.SearchResult(
                                            item.path("title").asText(""), item.path("url").asText(""),
                                            item.path("snippet").asText(""), null, null, null));
                                }
                                mcpContexts.collectSearch(assistantId,
                                        args.path("query").asText(""), collected);
                            } catch (Exception ignored) { }
                        }
                        Map<String, Object> end = new LinkedHashMap<>();
                        end.put("name", call.name());
                        end.put("args", args);
                        end.put("status", "end");
                        end.put("rowCount", outcome.rowCount());
                        if (outcome.proposalId() != null) end.put("proposalId", outcome.proposalId());
                        if (outcome.needsConfirm()) end.put("needsConfirm", true);
                        if (outcome.error() != null) end.put("error", outcome.error());
                        registry.tool(assistantId, end);
                        toolLog.add(end);

                        Map<String, Object> toolMessage = new LinkedHashMap<>();
                        toolMessage.put("role", "tool");
                        toolMessage.put("tool_call_id", call.id());
                        toolMessage.put("content", outcome.content());
                        messages.add(toolMessage);
                    }
                    result = client.stream(config, messages, text -> {
                        if (cancelled.contains(assistantId)) throw new StopGeneration();
                        buffer.append(text);
                        registry.delta(assistantId, text);
                    }, text -> {
                        if (cancelled.contains(assistantId)) throw new StopGeneration();
                        reasoning.append(text);
                        registry.reason(assistantId, text);
                    }, specs, ctx);
                }

                if (buffer.length() == 0 && reasoning.length() == 0) {
                    // 空回答不要静默存成 DONE：界面上看着就是「卡了半天没反应」
                    throw new IllegalStateException("模型没有返回内容，请重试或更换模型。");
                }
                repo.finishMessage(assistantId, buffer.toString(), "DONE", null,
                        result.promptTokens(), result.completionTokens(), result.totalTokens(),
                        reasoning.toString());
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("messageId", assistantId);
                meta.put("promptTokens", result.promptTokens());
                meta.put("completionTokens", result.completionTokens());
                meta.put("totalTokens", result.totalTokens());
                registry.done(assistantId, meta);
            } catch (StopGeneration stopped) {
                repo.finishMessage(assistantId, buffer.toString(), "STOPPED", null, null, null, null,
                        reasoning.toString());
                registry.done(assistantId, Map.of("messageId", assistantId, "stopped", true));
            } catch (Exception e) {
                String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                repo.finishMessage(assistantId, buffer.toString(), "FAILED", message, null, null, null,
                        reasoning.toString());
                registry.error(assistantId, message);
            } finally {
                // 按需搜索的结果在 MCP 工具里收集，生成结束后落库 + 推给前端展示来源 chip
                try {
                    var collected = mcpContexts.drainSearches(assistantId);
                    if (collected != null && !collected.results().isEmpty()) {
                        repo.saveSearch(assistantId, json.writeValueAsString(
                                new com.cdcplatform.model.agent.AgentModels.SearchPayload(
                                        collected.query(), collected.results(),
                                        com.cdcplatform.model.agent.AgentModels.SearchStatus.OK.name())));
                        Map<String, Object> toolEvent = new LinkedHashMap<>();
                        toolEvent.put("name", "web_search");
                        toolEvent.put("status", "end");
                        toolEvent.put("rowCount", collected.results().size());
                        toolEvent.put("query", collected.query());
                        registry.tool(assistantId, toolEvent);
                        toolLog.add(toolEvent);
                    }
                } catch (Exception ignored) { /* 落库失败不影响回答本身 */ }
                // 工具事件与页面上下文落库：刷新后仍能看到工具卡片，重试时能还原上下文
                try {
                    if (!toolLog.isEmpty()) repo.saveTools(assistantId, json.writeValueAsString(toolLog));
                    if (ctx != null) {
                        Map<String, Object> ctxMap = new LinkedHashMap<>();
                        ctxMap.put("dashboardId", ctx.dashboardId());
                        ctxMap.put("flowId", ctx.flowId());
                        ctxMap.put("mode", ctx.mode());
                        ctxMap.put("allowSearch", ctx.allowSearch());
                        repo.saveContext(assistantId, json.writeValueAsString(ctxMap));
                    }
                } catch (Exception ignored) { }
                cancelled.remove(assistantId);
            }
        });
    }

    /**
     * 判断当前配置能否真的发起请求。
     *
     * <p>API 通道要服务地址和模型名；CLI 通道借本机进程，只需要命令，不填地址和密钥。
     */
    static void requireConfigured(Config config) {
        boolean ready = config != null && config.enabled() && (config.isCli()
                ? notBlank(config.command())
                : notBlank(config.baseUrl()) && notBlank(config.model()));
        if (!ready) throw new IllegalStateException("智能体模型尚未配置，请联系管理员");
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    public Conversation requireConversation(long id, long ownerId) {
        // 资源不存在用 404：前端据此判断「本地记的会话已被删」，自动重建而不是弹错误
        return repo.conversation(id, ownerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在或不属于当前用户"));
    }

    public Message requireMessage(long id, long ownerId) {
        return repo.message(id)
                .filter(message -> repo.conversation(message.conversationId(), ownerId).isPresent())
                .orElseThrow(() -> new IllegalArgumentException("消息不存在或不属于当前用户"));
    }

    private static final class StopGeneration extends RuntimeException {}
}
