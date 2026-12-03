-- 每个模型的上下文窗口不同：CLI 用 --autocompact 控制，API 模型用来估算上下文预算
ALTER TABLE agent_model ADD COLUMN context_window VARCHAR(32) DEFAULT '';
