package com.cdcplatform.service.agent;

import com.cdcplatform.config.AgentProperties;
import com.cdcplatform.model.agent.AgentProposal;
import com.cdcplatform.repository.AgentProposalRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 提案状态机：生成 → 确认/拒绝 → 执行 → 成功/失败/过期。
 *
 * <p>并发保护靠 {@link AgentProposalRepository#claim} 的 CAS：双击或双端同时确认，只有一个能进执行态。
 */
@Service
public class AgentProposalService {
    private final AgentProposalRepository proposals;
    private final AgentProperties properties;
    private final AgentWriteService writer;
    private final ObjectMapper json;

    public AgentProposalService(AgentProposalRepository proposals, AgentProperties properties,
                                AgentWriteService writer, ObjectMapper json) {
        this.proposals = proposals;
        this.properties = properties;
        this.writer = writer;
        this.json = json;
    }

    /** 工具调用时生成提案；不写业务数据。 */
    public AgentProposal create(long messageId, long conversationId, long ownerId,
                                String toolName, String kind, String targetType, Long targetId,
                                Integer baseVersion, String argsJson, String previewJson,
                                String createdBy) {
        if (!properties.isWriteEnabled()) throw new IllegalStateException("写能力已停用");
        long id = proposals.nextId();
        OffsetDateTime now = OffsetDateTime.now();
        AgentProposal proposal = new AgentProposal(id, messageId, conversationId, ownerId, toolName,
                kind, targetType, targetId, baseVersion, argsJson, previewJson, "PENDING",
                null, null, createdBy, now, now.plusSeconds(properties.getProposalTtlSeconds()), null, null);
        proposals.insert(proposal);
        return proposal;
    }

    /** 确认执行：权限 → CAS 抢执行权 → 事务内写库 → 标记结果。 */
    public AgentProposal confirm(long id, long ownerId, String role, String username) {
        if (!properties.isWriteEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "写能力已停用");
        }
        AgentProposal proposal = proposals.find(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "提案不存在"));
        if (proposal.ownerId() != ownerId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只能确认自己的提案");
        }
        if (!"ADMIN".equals(role)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前角色不能执行写操作");
        }
        if (proposal.expired()) {
            proposals.expireOverdue();
            throw new ResponseStatusException(HttpStatus.GONE, "提案已过期，请让 AI 重新生成");
        }
        if (!proposal.pending()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "提案当前状态：" + proposal.status());
        }
        if (proposals.claim(id, ownerId, username) == 0) {
            AgentProposal current = proposals.find(id).orElse(proposal);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "提案当前状态：" + current.status());
        }
        try {
            Object result = writer.execute(proposal, username);
            proposals.markSucceeded(id, json.writeValueAsString(result));
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            proposals.markFailed(id, message.length() > 900 ? message.substring(0, 900) : message);
            throw new ResponseStatusException(HttpStatus.CONFLICT, message, e);
        }
        return proposals.find(id).orElse(proposal);
    }

    public AgentProposal reject(long id, long ownerId, String username) {
        AgentProposal proposal = proposals.find(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "提案不存在"));
        if (proposal.ownerId() != ownerId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只能放弃自己的提案");
        }
        if (proposals.reject(id, ownerId, username) == 0) {
            AgentProposal current = proposals.find(id).orElse(proposal);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "提案当前状态：" + current.status());
        }
        return proposals.find(id).orElse(proposal);
    }

    public List<AgentProposal> list(long conversationId, long ownerId) {
        return proposals.listByConversation(conversationId, ownerId);
    }

    public AgentProposal get(long id, long ownerId) {
        AgentProposal proposal = proposals.find(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "提案不存在"));
        if (proposal.ownerId() != ownerId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看该提案");
        }
        return proposal;
    }

    /** 定时兜底：过期置 EXPIRED，卡在执行态的置 FAILED。 */
    @Scheduled(fixedDelay = 60_000)
    public void sweep() {
        proposals.expireOverdue();
        proposals.failStuck();
    }
}
