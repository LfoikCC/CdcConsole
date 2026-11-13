-- 数据流调度：定时（cron）或固定间隔二选一，状态直接落在 dev_flow 上。
-- 不建单独调度表：一个数据流最多一条调度，跟着行一起删最省事，也不会留下孤儿配置。
--
-- schedule_next_run_at 是排期点，schedule_pending_at 非空表示「已到点但上次还在跑」，
-- 等运行结束后由调度器补跑一次（队列深度 1，不堆积）。
-- schedule_revision 是乐观锁：调度器抢到一条后用它做条件更新，多实例也不会重复触发。
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_type VARCHAR(16);
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_cron VARCHAR(120);
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_interval_seconds BIGINT;
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_next_run_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_pending_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_error VARCHAR(500);
ALTER TABLE dev_flow ADD COLUMN IF NOT EXISTS schedule_error_at TIMESTAMP WITH TIME ZONE;

-- 调度器每秒扫一次「启用且到期」，没有这个索引就是在全表上做过滤
CREATE INDEX IF NOT EXISTS idx_dev_flow_schedule_due ON dev_flow(schedule_enabled, schedule_next_run_at);

-- 串行化的兜底查询：同一数据流是否还有 RUNNING 的运行记录
CREATE INDEX IF NOT EXISTS idx_dev_flow_run_status ON dev_flow_run(flow_id, status);
