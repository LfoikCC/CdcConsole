-- 联网搜索改为免密钥的 Bing 抓取，不再需要服务商配置与密钥。
-- 只删搜索配置三列；模型密钥 api_key 与搜索结果 search_json 保留。
ALTER TABLE agent_config DROP COLUMN IF EXISTS search_provider;
ALTER TABLE agent_config DROP COLUMN IF EXISTS search_api_key;
ALTER TABLE agent_config DROP COLUMN IF EXISTS search_max_results;
