package com.cdcplatform.repository;

import com.cdcplatform.model.agent.AgentProposal;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 提案持久层。状态流转全部用单条 UPDATE 做 CAS，避免"先查后改"的并发窗口。
 */
@Repository
public class AgentProposalRepository {
    private final JdbcClient jdbc;

    public AgentProposalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        return jdbc.sql("SELECT NEXT VALUE FOR cdc_config_id").query(Long.class).single();
    }

    public void insert(AgentProposal p) {
        jdbc.sql("""
                INSERT INTO agent_proposal(id, message_id, conversation_id, owner_id, tool_name, kind,
                       target_type, target_id, base_version, args_json, preview_json, status,
                       created_by, expires_at)
                VALUES (:id, :msg, :conv, :owner, :tool, :kind, :ttype, :tid, :ver, :args, :preview,
                        'PENDING', :by, :expires)
                """)
                .param("id", p.id()).param("msg", p.messageId()).param("conv", p.conversationId())
                .param("owner", p.ownerId()).param("tool", p.toolName()).param("kind", p.kind())
                .param("ttype", p.targetType()).param("tid", p.targetId()).param("ver", p.baseVersion())
                .param("args", p.argsJson() == null ? "{}" : p.argsJson())
                .param("preview", p.previewJson())
                .param("by", p.createdBy()).param("expires", p.expiresAt()).update();
    }

    public Optional<AgentProposal> find(long id) {
        return jdbc.sql("SELECT * FROM agent_proposal WHERE id = :id")
                .param("id", id).query((rs, n) -> read(rs)).optional();
    }

    public List<AgentProposal> listByConversation(long conversationId, long ownerId) {
        return jdbc.sql("""
                SELECT * FROM agent_proposal
                 WHERE conversation_id = :conv AND owner_id = :owner
                 ORDER BY id
                """).param("conv", conversationId).param("owner", ownerId)
                .query((rs, n) -> read(rs)).list();
    }

    public List<AgentProposal> listByMessage(long messageId) {
        return jdbc.sql("SELECT * FROM agent_proposal WHERE message_id = :msg ORDER BY id")
                .param("msg", messageId).query((rs, n) -> read(rs)).list();
    }

    public int countByMessage(long messageId) {
        return jdbc.sql("SELECT COUNT(*) FROM agent_proposal WHERE message_id = :msg")
                .param("msg", messageId).query(Integer.class).single();
    }

    /**
     * CAS 进入执行态：只有本人、PENDING、未过期才能抢到。
     *
     * @return 1=抢到，0=没抢到（不存在/非本人/非 PENDING/已过期）
     */
    public int claim(long id, long ownerId, String user) {
        return jdbc.sql("""
                UPDATE agent_proposal
                   SET status = 'EXECUTING', confirmed_by = :user, confirmed_at = CURRENT_TIMESTAMP
                 WHERE id = :id AND owner_id = :owner AND status = 'PENDING'
                   AND expires_at > CURRENT_TIMESTAMP
                """).param("id", id).param("owner", ownerId).param("user", user).update();
    }

    public void markSucceeded(long id, String resultJson) {
        jdbc.sql("""
                UPDATE agent_proposal SET status = 'CONFIRMED', result_json = :result, error_message = NULL
                 WHERE id = :id
                """).param("id", id).param("result", resultJson).update();
    }

    public void markFailed(long id, String errorMessage) {
        jdbc.sql("UPDATE agent_proposal SET status = 'FAILED', error_message = :err WHERE id = :id")
                .param("id", id).param("err", errorMessage == null ? "" : errorMessage).update();
    }

    /** PENDING → REJECTED；返回 1 表示确实拒绝了。 */
    public int reject(long id, long ownerId, String user) {
        return jdbc.sql("""
                UPDATE agent_proposal
                   SET status = 'REJECTED', confirmed_by = :user, confirmed_at = CURRENT_TIMESTAMP
                 WHERE id = :id AND owner_id = :owner AND status = 'PENDING'
                """).param("id", id).param("owner", ownerId).param("user", user).update();
    }

    /** 过期扫描：把超时未确认的提案置 EXPIRED。 */
    public int expireOverdue() {
        return jdbc.sql("""
                UPDATE agent_proposal SET status = 'EXPIRED'
                 WHERE status = 'PENDING' AND expires_at <= CURRENT_TIMESTAMP
                """).update();
    }

    /** 执行中断兜底：卡在 EXECUTING 超过 5 分钟的置 FAILED。 */
    public int failStuck() {
        return jdbc.sql("""
                UPDATE agent_proposal
                   SET status = 'FAILED', error_message = '执行中断，请重新生成'
                 WHERE status = 'EXECUTING'
                   AND confirmed_at < DATEADD('MINUTE', -5, CURRENT_TIMESTAMP)
                """).update();
    }

    private static AgentProposal read(ResultSet rs) throws SQLException {
        return new AgentProposal(rs.getLong("id"), rs.getLong("message_id"),
                rs.getLong("conversation_id"), rs.getLong("owner_id"),
                rs.getString("tool_name"), rs.getString("kind"), rs.getString("target_type"),
                (Long) rs.getObject("target_id"), (Integer) rs.getObject("base_version"),
                rs.getString("args_json"), rs.getString("preview_json"), rs.getString("status"),
                rs.getString("result_json"), rs.getString("error_message"), rs.getString("created_by"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getString("confirmed_by"),
                rs.getObject("confirmed_at", OffsetDateTime.class));
    }
}
