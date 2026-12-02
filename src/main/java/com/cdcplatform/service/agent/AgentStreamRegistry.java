package com.cdcplatform.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 流式生成的内存登记处：持有已产生的片段和当前订阅者。
 *
 * <p>为什么要 buffer：刷新页面、换标签、断线重连时，GET 流要能把已经生成的内容重放一遍，
 * 否则用户会看到半截回答。生成本身在 AgentChatService 的虚拟线程里跑，这里只管转发。
 */
@Service
public class AgentStreamRegistry {
    private static final long TIMEOUT = 10 * 60 * 1000L;

    private static final class Session {
        final List<String> chunks = new ArrayList<>();
        final List<String> reasonChunks = new ArrayList<>();
        final List<Map<String, Object>> toolEvents = new ArrayList<>();
        final List<SseEmitter> subscribers = new ArrayList<>();
        boolean finished;
        long finishedAt;
        String endEvent;
        String endData;
    }

    private final ConcurrentHashMap<Long, Session> sessions = new ConcurrentHashMap<>();
    private final ObjectMapper json;

    public AgentStreamRegistry(ObjectMapper json) {
        this.json = json;
    }

    @PostConstruct
    public void recoverStale() {
        // 服务启动后不再有内存里的流；由 AgentChatService 在启动时把 DB 里的 STREAMING 标 FAILED
    }

    /** GET 流：先重放已有片段，再订阅后续 delta。终态则一次性发完就关闭。 */
    public SseEmitter subscribe(long messageId) {
        Session session = sessions.computeIfAbsent(messageId, key -> new Session());
        SseEmitter emitter = new SseEmitter(TIMEOUT);
        emitter.onCompletion(() -> remove(messageId, emitter));
        emitter.onTimeout(() -> remove(messageId, emitter));
        emitter.onError(error -> remove(messageId, emitter));
        synchronized (session) {
            session.subscribers.add(emitter);
            try {
                emitter.send(SseEmitter.event().name("meta").data(Map.of("messageId", messageId)));
                // 先重放思考过程，再重放正文，这样刷新页面看到的内容顺序和生成时一致
                for (String chunk : session.reasonChunks) send(emitter, "reason", Map.of("text", chunk));
                for (Map<String, Object> event : session.toolEvents) send(emitter, "tool", event);
                for (String chunk : session.chunks) send(emitter, "delta", Map.of("text", chunk));
                if (session.finished) {
                    send(emitter, session.endEvent, session.endData == null ? Map.of() : json.readTree(session.endData));
                    emitter.complete();
                    session.subscribers.remove(emitter);
                }
            } catch (Exception e) {
                remove(messageId, emitter);
            }
        }
        return emitter;
    }

    /** 由 AgentChatService 在发起生成前调用，保证 subscribe 能看到一个空 session。 */
    public void begin(long messageId) {
        sessions.computeIfAbsent(messageId, key -> new Session());
    }

    public void delta(long messageId, String text) {
        if (text == null || text.isEmpty()) return;
        Session session = sessions.get(messageId);
        if (session == null) return;
        synchronized (session) {
            session.chunks.add(text);
            broadcast(session, "delta", Map.of("text", text));
        }
    }

    public void reason(long messageId, String text) {
        if (text == null || text.isEmpty()) return;
        Session session = sessions.get(messageId);
        if (session == null) return;
        synchronized (session) {
            session.reasonChunks.add(text);
            broadcast(session, "reason", Map.of("text", text));
        }
    }

    /** 工具调用过程：start / end 都推，刷新页面能重放已经发生的查询。 */
    public void tool(long messageId, Map<String, Object> payload) {
        Session session = sessions.get(messageId);
        if (session == null) return;
        synchronized (session) {
            session.toolEvents.add(payload);
            broadcast(session, "tool", payload);
        }
    }

    public void done(long messageId, Map<String, Object> usage) {
        finish(messageId, "done", usage);
    }

    public void error(long messageId, String message) {
        finish(messageId, "error", Map.of("message", message == null ? "生成失败" : message));
    }

    private void finish(long messageId, String event, Object payload) {
        Session session = sessions.computeIfAbsent(messageId, key -> new Session());
        synchronized (session) {
            session.finished = true;
            session.finishedAt = System.currentTimeMillis();
            session.endEvent = event;
            try {
                session.endData = json.writeValueAsString(payload);
            } catch (Exception e) {
                session.endData = "{}";
            }
            broadcast(session, event, payload);
            for (SseEmitter emitter : new ArrayList<>(session.subscribers)) {
                try { emitter.complete(); } catch (Exception ignored) { }
            }
            session.subscribers.clear();
        }
    }

    private void broadcast(Session session, String event, Object payload) {
        for (SseEmitter emitter : new ArrayList<>(session.subscribers)) {
            try { send(emitter, event, payload); }
            catch (Exception e) { removeFrom(session, emitter); }
        }
    }

    private void send(SseEmitter emitter, String event, Object payload) throws IOException {
        emitter.send(SseEmitter.event().name(event).data(payload, MediaType.APPLICATION_JSON));
    }

    private void remove(long messageId, SseEmitter emitter) {
        Session session = sessions.get(messageId);
        if (session == null) return;
        synchronized (session) { removeFrom(session, emitter); }
    }

    private void removeFrom(Session session, SseEmitter emitter) {
        session.subscribers.remove(emitter);
    }

    /** 已完成超过 30 分钟的 session 释放掉，避免内存随会话数无限增长。 */
    @Scheduled(fixedDelay = 600_000)
    public void cleanupFinished() {
        long cutoff = System.currentTimeMillis() - 30 * 60 * 1000L;
        sessions.entrySet().removeIf(entry -> {
            Session session = entry.getValue();
            synchronized (session) {
                return session.finished && session.finishedAt > 0 && session.finishedAt < cutoff;
            }
        });
    }

    /** 每 15 秒心跳：长时间没 delta 时防止反向代理掐断连接。 */
    @Scheduled(fixedDelay = 15000)
    public void heartbeat() {
        for (Map.Entry<Long, Session> entry : sessions.entrySet()) {
            Session session = entry.getValue();
            synchronized (session) {
                for (SseEmitter emitter : new ArrayList<>(session.subscribers)) {
                    try { emitter.send(SseEmitter.event().comment("ping")); }
                    catch (Exception e) { removeFrom(session, emitter); }
                }
            }
        }
    }
}
