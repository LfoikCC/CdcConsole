package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.Config;
import com.cdcplatform.model.agent.AgentModels.Conversation;
import com.cdcplatform.model.agent.AgentModels.Message;
import com.cdcplatform.repository.AgentRepository;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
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
    private final AgentRepository repo;
    private final AgentPromptBuilder prompts;
    private final AgentModelClient client;
    private final AgentStreamRegistry registry;
    private final AgentSearchService search;
    private final AgentAttachmentService attachments;
    private final AgentToolRegistry tools;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final Set<Long> cancelled = ConcurrentHashMap.newKeySet();
    /** 共享的虚拟线程池：每条消息 new 一个 executor 会泄漏线程factory。 */
    private static final java.util.concurrent.ExecutorService GENERATORS =
            Executors.newVirtualThreadPerTaskExecutor();

    public AgentChatService(AgentRepository repo, AgentPromptBuilder prompts,
                            AgentModelClient client, AgentStreamRegistry registry,
                            AgentSearchService search, AgentAttachmentService attachments,
                            AgentToolRegistry tools, com.fasterxml.jackson.databind.ObjectMapper json) {
        this.repo = repo;
        this.prompts = prompts;
        this.client = client;
        this.registry = registry;
        this.search = search;
        this.attachments = attachments;
        this.tools = tools;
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

        // 搜索失败也要让模型知道：返回空列表时状态是 FAILED/EMPTY，提示词会明确说明没查到资料
        com.cdcplatform.service.agent.search.SearchOutcome searchOutcome = useSearch
                ? search.searchWithStatus(text.isBlank() ? (attachmentIds == null ? "" : "附件") : text)
                : null;
        List<com.cdcplatform.model.agent.AgentModels.SearchResult> sources =
                (searchOutcome == null || searchOutcome.results().isEmpty()) ? null : searchOutcome.results();
        com.cdcplatform.model.agent.AgentModels.SearchStatus searchStatus =
                searchOutcome == null ? null : searchOutcome.status();
        String searchDetail = searchOutcome == null || searchOutcome.errors().isEmpty()
                ? null : String.join("；", searchOutcome.errors());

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
        if (sources != null) {
            try {
                repo.saveSearch(assistantId, json.writeValueAsString(
                        new com.cdcplatform.model.agent.AgentModels.SearchPayload(text, sources,
                                searchStatus == null ? null : searchStatus.name())));
            } catch (Exception ignored) { /* 存不下来不影响回答本身 */ }
        }
        cancelled.remove(assistantId);
        generate(assistantId, conversationId, history, text.isBlank() ? "请查看我发送的附件" : text,
                config, sources, parts, ctx, searchStatus, searchDetail);
        return new SentMessage(conversationId, userId, assistantId, useSearch && sources == null, searchStatus);
    }

    public long regenerate(long ownerId, long assistantId) {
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
        cancelled.remove(newId);
        generate(newId, old.conversationId(), history, lastUser.content(), config, sources, null, null,
                searchStatus, searchDetail);
        return newId;
    }

    public void stop(long ownerId, long messageId) {
        Message message = requireMessage(messageId, ownerId);
        if (!"STREAMING".equals(message.status())) return;
        cancelled.add(messageId);
    }

    private static final int MAX_TOOL_ROUNDS = 3;

    /** CLI 通道用不了工具，先讲清楚，避免模型假装查过或只吐一个 tool_use。 */
    private static final String CLI_NO_TOOLS = """
            当前通道不能调用任何工具。遇到需要查询看板、卡片或具体数值的问题，
            请直接说明需要切换到支持工具调用的模型（系统设置 → 智能体 → 选 API 类型的模型），
            不要声称已经查询，也不要编造数字。其余问题正常回答。
            """;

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
            try {
                var messages = prompts.build(history, userContent, sources, contentParts,
                        searchStatus, searchDetail);
                if (config.isCli()) {
                    // CLI 通道禁用了工具：不说明白，模型会尝试调用并只输出 tool_use，界面上就是一片空白
                    messages.add(Map.of("role", "system", "content", CLI_NO_TOOLS));
                }
                var specs = tools.specs();
                var result = client.stream(config, messages, text -> {
                    if (cancelled.contains(assistantId)) throw new StopGeneration();
                    buffer.append(text);
                    registry.delta(assistantId, text);
                }, text -> {
                    if (cancelled.contains(assistantId)) throw new StopGeneration();
                    reasoning.append(text);
                    registry.reason(assistantId, text);
                }, specs);

                // function calling 闭环：模型要查数据 → 本地执行工具 → role:tool 回灌 → 再生成
                Map<String, Integer> repeats = new java.util.HashMap<>();
                for (int round = 0; round < MAX_TOOL_ROUNDS && !result.toolCalls().isEmpty(); round += 1) {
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
                        var outcome = times > 2
                                ? new AgentToolRegistry.ToolResult("{\"error\":\"同一查询重复调用过多\"}", 0, "重复调用")
                                : tools.execute(call.name(), args, ctx);
                        Map<String, Object> end = new LinkedHashMap<>();
                        end.put("name", call.name());
                        end.put("args", args);
                        end.put("status", "end");
                        end.put("rowCount", outcome.rowCount());
                        if (outcome.error() != null) end.put("error", outcome.error());
                        registry.tool(assistantId, end);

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
                    }, specs);
                }

                if (buffer.length() == 0 && reasoning.length() == 0) {
                    // 空回答不要静默存成 DONE：界面上看着就是「卡了半天没反应」
                    throw new IllegalStateException(config.isCli()
                            ? "模型没有返回内容。当前通道不支持看板数据查询，需要具体数值请切换到 API 类型的模型。"
                            : "模型没有返回内容，请重试或更换模型。");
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
