-- V11: 票 M2-08 估值域接入——fuyao valuations 快照本地缓存（选股估值条件的
-- 数据面）。按 (thscode, trade_date) 一行一日：同日重拉覆盖（DO UPDATE），
-- 历史自然累积，为 PE/PB 分位（当日值在本地历史的百分位）提供观测序列。
-- 拉取由 ValuationRefreshExe 批量（单次 100 只上限）+ 限速间隔执行，全局
-- SYSTEM 密钥链（env → sys_data_source_pool），缓存全局共享、用户级只读。
CREATE TABLE valuation_snapshots (
    id         BIGSERIAL        PRIMARY KEY,
    thscode    VARCHAR(16)      NOT NULL,
    trade_date DATE             NOT NULL,
    pe_ttm     DOUBLE PRECISION,                -- null = 未披露，禁止补零
    pe_mrq     DOUBLE PRECISION,
    pb_mrq     DOUBLE PRECISION,
    ps_ttm     DOUBLE PRECISION,
    pcf_ttm    DOUBLE PRECISION,
    fetched_at TIMESTAMPTZ      NOT NULL DEFAULT now(),
    CONSTRAINT uq_valuation_symbol_day UNIQUE (thscode, trade_date)
);

-- 分位查询：单标的近 N 日观测升序
CREATE INDEX idx_valuation_symbol_date ON valuation_snapshots (thscode, trade_date DESC);
-- 陈旧度判定与全市场最新日查询
CREATE INDEX idx_valuation_date ON valuation_snapshots (trade_date DESC);
