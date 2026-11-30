-- 智能体附件：文件落在 cdc.agent.attachment-directory 下，元数据入表，按用户隔离。
CREATE TABLE IF NOT EXISTS agent_attachment (
  id BIGINT PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  file_name VARCHAR(255) NOT NULL,
  content_type VARCHAR(120),
  size_bytes BIGINT NOT NULL,
  storage_path VARCHAR(500) NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_agent_att_owner FOREIGN KEY (owner_id) REFERENCES console_user(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_agent_att_owner ON agent_attachment(owner_id, id DESC);

-- 消息里的附件清单（JSON 数组）：刷新后仍能展示缩略图与下载入口。
ALTER TABLE agent_message ADD COLUMN IF NOT EXISTS attachments_json CLOB;
