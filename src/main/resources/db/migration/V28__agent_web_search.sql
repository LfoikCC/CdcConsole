-- 智能体联网搜索：配置放在 agent_config 单行里，结果随助手消息一起存，
-- 这样刷新页面后「搜索了 N 个网页」的入口还在。
ALTER TABLE agent_config ADD COLUMN IF NOT EXISTS search_provider VARCHAR(20) DEFAULT '';
ALTER TABLE agent_config ADD COLUMN IF NOT EXISTS search_api_key VARCHAR(1000) DEFAULT '';
ALTER TABLE agent_config ADD COLUMN IF NOT EXISTS search_max_results INT DEFAULT 5;
ALTER TABLE agent_message ADD COLUMN IF NOT EXISTS search_json CLOB;
