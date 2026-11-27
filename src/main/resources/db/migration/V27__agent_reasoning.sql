-- 部分兼容网关会返回模型的思考过程（DeepSeek 的 reasoning_content 等）。
-- 单独存一列：正文给 Markdown 渲染，思考过程给折叠面板，两者不混在一起。
ALTER TABLE agent_message ADD COLUMN IF NOT EXISTS reasoning CLOB;
