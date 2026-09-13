-- V33: 候选票 03 决策信号闭环（吸收 spec .scratch/upstream-absorb-20260913/）——
-- M5 个股分析报告（decision 专家）抽取的结构化决策信号 + 1/3/5/10 日前向收益
-- 归因 + Beta 先验权重自学习（应用层计算，表只存原料）。系统级产物（同 reports
-- V24：非 per-user，全登录用户可读）；UNIQUE(report_id) 幂等（一报告至多一信号）。
-- eval_Nd = {"close":收,"ret_pct":前向收益%,"hit":方向命中}（watch 恒 null 不参与
-- 统计——观望无方向可言，造 hit/miss 即臆造）。
CREATE TABLE decision_signals (
    id            BIGSERIAL    PRIMARY KEY,
    report_id     VARCHAR(32)  NOT NULL,
    symbol        VARCHAR(16)  NOT NULL,
    trade_date    DATE         NOT NULL,
    period        VARCHAR(16)  NOT NULL,
    action        VARCHAR(8)   NOT NULL,   -- buy/watch/sell（抽取校验，非法即丢弃不落库）
    score         INT,                     -- 0-100（越界置 null，不夹幅造值）
    confidence    VARCHAR(8),              -- high/medium/low
    entry_price   DOUBLE PRECISION,
    stop_price    DOUBLE PRECISION,
    target_price_1 DOUBLE PRECISION,
    target_price_2 DOUBLE PRECISION,
    base_close    DOUBLE PRECISION,        -- 评估基准 = 基准交易日 enriched 前复权收
    eval_status   VARCHAR(8)   NOT NULL DEFAULT 'pending',  -- pending/partial/done/no_base
    eval_1d       JSONB,
    eval_3d       JSONB,
    eval_5d       JSONB,
    eval_10d      JSONB,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_decision_signals_report UNIQUE (report_id)
);

-- 信号列表读路径（按标的/日期）与统计聚合
CREATE INDEX idx_decision_signals_date ON decision_signals (trade_date DESC, id DESC);
CREATE INDEX idx_decision_signals_symbol ON decision_signals (symbol, trade_date DESC);
