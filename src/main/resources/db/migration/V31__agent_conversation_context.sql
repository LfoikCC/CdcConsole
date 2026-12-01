-- 浮窗会话按页面隔离：context_key 记录归属（d-<看板ID> 表示某个看板，general 表示通用）。
-- 用独立字段而不是从标题里猜，看板改名或重名都不会串。
ALTER TABLE agent_conversation ADD COLUMN IF NOT EXISTS context_key VARCHAR(120);
CREATE INDEX IF NOT EXISTS idx_agent_conv_context ON agent_conversation(owner_id, context_key, updated_at DESC);
