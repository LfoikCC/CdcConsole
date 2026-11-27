-- 智能体应用：会话、消息与模型配置。
--
-- 流式回复只在结束时写一次 content（H2 单写者，逐 token 更新会锁竞争且 CLOB 抖动），
-- 流中文本由 AgentStreamRegistry 保存在内存里，GET 流会先重放再续播。
-- 会话按用户隔离：owner_id 外键到 console_user，删用户时会话与消息一起清掉。
CREATE TABLE IF NOT EXISTS agent_conversation (
  id BIGINT PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  title VARCHAR(120) NOT NULL,
  message_count INT NOT NULL DEFAULT 0,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  last_message_at TIMESTAMP WITH TIME ZONE,
  CONSTRAINT fk_agent_conv_owner FOREIGN KEY (owner_id) REFERENCES console_user(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_agent_conv_owner ON agent_conversation(owner_id, updated_at DESC);

CREATE TABLE IF NOT EXISTS agent_message (
  id BIGINT PRIMARY KEY,
  conversation_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL,
  content CLOB NOT NULL DEFAULT '',
  -- DONE / STREAMING / STOPPED / FAILED
  status VARCHAR(16) NOT NULL DEFAULT 'DONE',
  error_message VARCHAR(1000),
  model VARCHAR(120),
  prompt_tokens INT,
  completion_tokens INT,
  total_tokens INT,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  completed_at TIMESTAMP WITH TIME ZONE,
  CONSTRAINT fk_agent_msg_conv FOREIGN KEY (conversation_id) REFERENCES agent_conversation(id) ON DELETE CASCADE,
  CONSTRAINT ck_agent_msg_role CHECK (role IN ('user', 'assistant')),
  CONSTRAINT ck_agent_msg_status CHECK (status IN ('DONE', 'STREAMING', 'STOPPED', 'FAILED'))
);
CREATE INDEX IF NOT EXISTS idx_agent_msg_conv ON agent_message(conversation_id, id);

-- 模型配置只有一行；api_key 与邮件密码一样明文入库，对外只回掩码。
CREATE TABLE IF NOT EXISTS agent_config (
  id INT PRIMARY KEY,
  enabled BOOLEAN NOT NULL DEFAULT FALSE,
  base_url VARCHAR(500),
  api_key VARCHAR(1000) NOT NULL DEFAULT '',
  model VARCHAR(120),
  max_tokens INT NOT NULL DEFAULT 2048,
  timeout_seconds INT NOT NULL DEFAULT 120,
  updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
MERGE INTO agent_config (id, enabled) KEY (id) VALUES (1, FALSE);
