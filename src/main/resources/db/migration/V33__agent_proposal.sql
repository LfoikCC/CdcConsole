-- 智能体提案：AI 产出的「待执行方案」。只有 confirm 接口能在事务内真正写库。
CREATE TABLE IF NOT EXISTS agent_proposal (
  id BIGINT PRIMARY KEY,
  message_id BIGINT NOT NULL,
  conversation_id BIGINT NOT NULL,
  owner_id BIGINT NOT NULL,
  tool_name VARCHAR(64) NOT NULL,
  kind VARCHAR(32) NOT NULL,
  target_type VARCHAR(16),
  target_id BIGINT,
  base_version INT,
  args_json CLOB NOT NULL,
  preview_json CLOB,
  status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  result_json CLOB,
  error_message VARCHAR(1000),
  created_by VARCHAR(120),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  confirmed_by VARCHAR(120),
  confirmed_at TIMESTAMP WITH TIME ZONE,
  CONSTRAINT fk_agent_proposal_msg FOREIGN KEY (message_id)
      REFERENCES agent_message(id) ON DELETE CASCADE,
  CONSTRAINT ck_agent_proposal_status CHECK
      (status IN ('PENDING','EXECUTING','CONFIRMED','REJECTED','EXPIRED','FAILED'))
);

CREATE INDEX IF NOT EXISTS idx_agent_proposal_msg ON agent_proposal(message_id, id);
CREATE INDEX IF NOT EXISTS idx_agent_proposal_own ON agent_proposal(owner_id, status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_agent_proposal_sweep ON agent_proposal(status, expires_at);

-- 工具调用过程与页面上下文随消息落库：刷新后仍能看到工具卡片、重试时能还原上下文。
ALTER TABLE agent_message ADD COLUMN IF NOT EXISTS tool_json CLOB;
ALTER TABLE agent_message ADD COLUMN IF NOT EXISTS context_json CLOB;
