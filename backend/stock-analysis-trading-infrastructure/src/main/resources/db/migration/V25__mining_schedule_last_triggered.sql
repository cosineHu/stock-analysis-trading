-- V25: 票 M5-04——周度自动挖掘调度消费的触发留痕列（spec Q3：M4.5 的周度自动挖掘
-- 调度消费并入调度票）。ReportScheduler（app/ai）在 mining_schedule.enabled=true 且
-- 当日 weekday 匹配且当日未触发过时调用 MiningRunExe.submit(source="scheduled")，
-- 成功后回写 last_triggered_date = 当日（PG 留痕 = 「窗口内已触发」判定面，调度器
-- 重启/多轮 tick 不重复发起）。单行表（id=1）加列即可，无需独立表：
--   * last_triggered_date 可空 DATE：null = 从未触发；历史值不影响判定（只比对当日）。
ALTER TABLE mining_schedule ADD COLUMN last_triggered_date DATE;
