-- 智能体会话按项目归类：文件夹挂在当前用户名下，会话通过 folder_id 归到某个项目。
-- 删文件夹时里面的会话上移到上一级（folder_id 置 NULL），会话本身不删。
CREATE TABLE IF NOT EXISTS agent_folder (
  id BIGINT PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  name VARCHAR(120) NOT NULL,
  parent_id BIGINT,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT fk_agent_folder_owner FOREIGN KEY (owner_id) REFERENCES console_user(id) ON DELETE CASCADE,
  CONSTRAINT fk_agent_folder_parent FOREIGN KEY (parent_id) REFERENCES agent_folder(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_agent_folder_owner ON agent_folder(owner_id, parent_id);

ALTER TABLE agent_conversation ADD COLUMN IF NOT EXISTS folder_id BIGINT;
ALTER TABLE agent_conversation ADD CONSTRAINT fk_agent_conv_folder
  FOREIGN KEY (folder_id) REFERENCES agent_folder(id) ON DELETE SET NULL;
CREATE INDEX IF NOT EXISTS idx_agent_conv_folder ON agent_conversation(folder_id);
