package com.cdcplatform.service.agent;

import com.cdcplatform.model.agent.AgentModels.Config;
import com.cdcplatform.model.agent.AgentModels.Conversation;
import com.cdcplatform.model.agent.AgentModels.Message;
import com.cdcplatform.repository.AgentRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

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
    private final OpenAiCompatibleClient client;
    private final AgentStreamRegistry registry;
    private final Set<Long> cancelled = ConcurrentHashMap.newKeySet();
    /** 共享的虚拟线程池：每条消息 new 一个 executor 会泄漏线程factory。 */
    private static final java.util.concurrent.ExecutorService GENERATORS =
            Executors.newVirtualThreadPerTaskExecutor();

    public AgentChatService(AgentRepository repo, AgentPromptBuilder prompts,
                            OpenAiCompatibleClient client, AgentStreamRegistry registry) {
        this.repo = repo;
        this.prompts = prompts;
        this.client = client;
        this.registry = registry;
    }

    @PostConstruct
    public void init() {
        repo.markStaleStreamingFailed();
    }

    public record SentMessage(long conversationId, long userMessageId, long assistantId) {}

    public SentMessage send(long ownerId, long conversationId, String content) {
        Conversation conversation = requireConversation(conversationId, ownerId);
        if (content == null || content.isBlank()) throw new IllegalArgumentException("消息内容不能为空");
        Config config = repo.config();
        if (!config.enabled() || config.baseUrl() == null || config.baseUrl().isBlank()
                || config.model() == null || config.model().isBlank()) {
            throw new IllegalStateException("智能体模型尚未配置，请联系管理员");
        }
        if (repo.hasStreaming(conversationId)) throw new IllegalStateException("当前会话还有一条回复正在生成");

        List<Message> history = repo.messages(conversationId);
        String title = conversation.title();
        if ("新对话".equals(title)) {
            String fresh = Arrays.stream(content.strip().split("\\s+"))
                    .filter(part -> !part.isBlank()).reduce((a, b) -> a + " " + b).orElse("");
            title = fresh.length() > 40 ? fresh.substring(0, 40) + "…" : fresh;
        }
        repo.titleIfEmpty(conversationId, title.isBlank() ? "新对话" : title);

        long userId = repo.nextId();
        long assistantId = repo.nextId();
        repo.insertMessage(userId, conversationId, "user", content, "DONE", null);
        repo.insertMessage(assistantId, conversationId, "assistant", "", "STREAMING", config.model());
        cancelled.remove(assistantId);
        generate(assistantId, conversationId, history, content, config);
        return new SentMessage(conversationId, userId, assistantId);
    }

    public long regenerate(long ownerId, long assistantId) {
        Message old = requireMessage(assistantId, ownerId);
        if (!"assistant".equals(old.role())) throw new IllegalArgumentException("只能重生成助手消息");
        Config config = repo.config();
        if (!config.enabled()) throw new IllegalStateException("智能体模型尚未配置");
        List<Message> history = repo.messages(old.conversationId()).stream()
                .filter(item -> item.id() < assistantId).toList();
        Message lastUser = history.stream().filter(item -> "user".equals(item.role()))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new IllegalArgumentException("找不到可重生成的用户消息"));
        if (repo.hasStreaming(old.conversationId())) throw new IllegalStateException("当前会话还有一条回复正在生成");

        long newId = repo.nextId();
        repo.insertMessage(newId, old.conversationId(), "assistant", "", "STREAMING", config.model());
        cancelled.remove(newId);
        generate(newId, old.conversationId(), history, lastUser.content(), config);
        return newId;
    }

    public void stop(long ownerId, long messageId) {
        Message message = requireMessage(messageId, ownerId);
        if (!"STREAMING".equals(message.status())) return;
        cancelled.add(messageId);
    }

    private void generate(long assistantId, long conversationId, List<Message> history,
                          String userContent, Config config) {
        registry.begin(assistantId);
        GENERATORS.submit(() -> {
            StringBuilder buffer = new StringBuilder();
            StringBuilder reasoning = new StringBuilder();
            try {
                var messages = prompts.build(history, userContent);
                var result = client.stream(config, messages, text -> {
                    if (cancelled.contains(assistantId)) throw new StopGeneration();
                    buffer.append(text);
                    registry.delta(assistantId, text);
                }, text -> {
                    if (cancelled.contains(assistantId)) throw new StopGeneration();
                    reasoning.append(text);
                    registry.reason(assistantId, text);
                });
                repo.finishMessage(assistantId, result.content(), "DONE", null,
                        result.promptTokens(), result.completionTokens(), result.totalTokens(),
                        result.reasoning());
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

    public Conversation requireConversation(long id, long ownerId) {
        return repo.conversation(id, ownerId)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或不属于当前用户"));
    }

    public Message requireMessage(long id, long ownerId) {
        return repo.message(id)
                .filter(message -> repo.conversation(message.conversationId(), ownerId).isPresent())
                .orElseThrow(() -> new IllegalArgumentException("消息不存在或不属于当前用户"));
    }

    private static final class StopGeneration extends RuntimeException {}
}
