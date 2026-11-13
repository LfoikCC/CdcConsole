-- 发布快照：发布页展示的是「上次点发布时」的内容。
--
-- 之前发布只是把 status 改成 PUBLISHED，编辑页保存卡片就是直接改同一批行，
-- 于是「改完卡片点完成」等于顺手发布了。现在发布时把卡片与看板筛选器冻结成一份 JSON，
-- 只读页只读这份快照，编辑器继续改草稿也不影响已发布的页面。
ALTER TABLE bi_dashboard ADD COLUMN IF NOT EXISTS published_json CLOB;
