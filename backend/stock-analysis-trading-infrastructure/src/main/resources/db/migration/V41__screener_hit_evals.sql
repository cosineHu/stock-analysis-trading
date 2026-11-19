-- V41: M16-P3 选股命中回灌统计（DSA 吸收件1 红线安全形态）——
-- 选股运行（screener_runs）的命中清单到期后批量对账：逐 symbol × 视野
-- 前向收益 + 方向命中（hit）+ 同期指数超额（excess_pct），如实入库并统计。
--
-- 设计纪律（照 V33 decision_signals 口径）：
--   1) 只统计，不校准不加权——本表无任何权重列，也读不到「AI 输出影响交易
--      决策的自动化链路」（荐股红线推论）；
--   2) 样本不足如实呈现（stats 暴露 n），不做置信度修饰；
--   3) no_base（基准日/视野日行情缺失）如实终态，不造价不插值。
--
-- 与 screener_runs 的 20 条/日 trim 解耦：evals 独立留存固化，对账原料不随
-- 运行快照过期消失。
CREATE TABLE screener_hit_evals (
    id           BIGSERIAL    PRIMARY KEY,
    user_id      BIGINT       NOT NULL,
    strategy_key VARCHAR(128) NOT NULL,
    as_of        DATE         NOT NULL,   -- 选股运行数据日（信号日）
    symbol       VARCHAR(16)  NOT NULL,
    horizon      INT          NOT NULL,   -- 前向交易日视野 (1/3/5/10)
    base_close   DOUBLE PRECISION,        -- 信号日 enriched 前复权收盘（缺失则 no_base）
    eval_status  VARCHAR(8)   NOT NULL DEFAULT 'pending',  -- pending/done/no_base
    eval         JSONB,       -- {close: 视野日收, ret_pct: 前向收益%, hit: 方向命中,
                              --  excess_pct: 同期指数超额%}
    settled_at   TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_screener_hit_evals UNIQUE (user_id, strategy_key, as_of, symbol, horizon)
);

-- 统计读路径：按用户 + 策略 + 视野聚合
CREATE INDEX idx_screener_hit_evals_user_strategy
    ON screener_hit_evals (user_id, strategy_key, horizon);
-- 结算扫描：pending 行按 as_of 升序取（先老后新）
CREATE INDEX idx_screener_hit_evals_pending
    ON screener_hit_evals (eval_status, as_of);
