-- V10: 票 M2-07 screener 两阶段编排——运行结果快照（缓存读路径的事实源，用户级隔离）。
-- 每次成功运行插入新行（不覆盖当日旧行）：
--   1) today_ever（当日曾命中并集）语义要求保留当日全部运行的可回放快照；
--   2) 查询侧「当日最新一次」由 (user_id, strategy_key, as_of) 索引 + created_at 倒序取首行；
--   3) 追加行数经应用侧按 (user_id, strategy_key, as_of) 保留最近 20 条封顶
--      （ScreenerRunRepository.trimKeepingLatest），无当日刷 run 的存储/LRU 放大面。
-- params：策略参数集（preset）/ 自定义条件集（run，strategy_key 固定 'custom'）。
-- result_snapshot：ScreenerResult 全量形状 {as_of, strategy, rows, total, elapsed_ms}。
CREATE TABLE screener_runs (
    id              BIGSERIAL    PRIMARY KEY,
    user_id         BIGINT       NOT NULL,
    strategy_key    VARCHAR(128) NOT NULL,           -- 策略 id；自定义条件选股为 'custom'
    params          JSONB,                           -- 策略参数 / 条件集（可空）
    as_of           DATE         NOT NULL,
    row_count       INT          NOT NULL DEFAULT 0,
    result_snapshot JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- 「当日最新一次」查询：user + strategy + 日 倒序取首（覆盖票07 缓存读全路径）
CREATE INDEX idx_screener_runs_user_strategy_day ON screener_runs (user_id, strategy_key, as_of DESC);
