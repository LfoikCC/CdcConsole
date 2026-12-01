-- 多模型配置：一行一个可选模型，同一时间只有一条 enabled。
-- agent_config 继续保留全局参数（max_tokens / timeout_seconds），避免大改现有读写路径。
CREATE TABLE IF NOT EXISTS agent_model (
  id BIGINT PRIMARY KEY,
  name VARCHAR(120) NOT NULL,
  type VARCHAR(20) NOT NULL,
  base_url VARCHAR(500),
  api_key VARCHAR(500),
  model VARCHAR(200),
  command VARCHAR(200),
  enabled BOOLEAN NOT NULL DEFAULT FALSE,
  sort_order INT NOT NULL DEFAULT 0,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 把现有的单模型配置迁移成第一条记录，升级后行为不变
INSERT INTO agent_model (id, name, type, base_url, api_key, model, enabled, sort_order)
SELECT 1, COALESCE(NULLIF(model, ''), '默认模型'), 'api', base_url, api_key, model, TRUE, 0
FROM agent_config
WHERE id = 1
  AND NOT EXISTS (SELECT 1 FROM agent_model);
