-- V5: 票15 盘前盘后管道 + 幂等恢复 + 数据质量校验
-- pipeline_jobs：管道任务运行历史，UNIQUE (job_name, trade_date) 即幂等键
-- （§12.5：交易日+任务名）——同一交易日同任务至多一条记录，重跑通过状态机
-- （RUNNING → SUCCEEDED/FAILED）复用同一行，不产生重复副作用。
CREATE TABLE pipeline_jobs (
    id            BIGSERIAL PRIMARY KEY,
    job_name      VARCHAR(64)  NOT NULL,               -- pre-market / post-market
    trade_date    DATE         NOT NULL,               -- 幂等键的交易日成分（北京时区）
    status        VARCHAR(16)  NOT NULL,               -- RUNNING / SUCCEEDED / FAILED
    started_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    finished_at   TIMESTAMPTZ,
    duration_ms   BIGINT,
    error_summary TEXT,
    UNIQUE (job_name, trade_date)
);

CREATE INDEX idx_pipeline_jobs_recent ON pipeline_jobs (trade_date DESC, id DESC);

-- data_quality_snapshots：盘后质量校验最新快照（按交易日一行，重启后可查）。
-- details 为 jsonb：{missing_symbols:[], anomalies:[], thresholds:{}} 明细。
CREATE TABLE data_quality_snapshots (
    trade_date       DATE PRIMARY KEY,
    missing_rate_bps INT  NOT NULL,
    dual_diff_rate_bps INT NOT NULL,
    anomaly_count    INT  NOT NULL,
    details          JSONB,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 质量阈值（config_definitions 注册，SYSTEM 层可覆盖；每次盘后校验即时解析）
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, description, sort)
VALUES
    ('market.quality.max-missing-rate-bps', 'market', 'INT', '500', 'SYSTEM',
     '日K缺失率告警阈值（基点，500 = 5%）：应到未到标的占比超阈值产生 QUALITY_ALERT 事件', 20),
    ('market.quality.max-dual-diff-rate-bps', 'market', 'INT', '1000', 'SYSTEM',
     '复权双源差异率告警阈值（基点，1000 = 10%）：超阈值差异事件占比超阈值产生 QUALITY_ALERT 事件', 21),
    ('market.quality.max-anomaly-count', 'market', 'INT', '50', 'SYSTEM',
     '异常值计数告警阈值（个）：涨跌幅越界/量为0价变 行数超阈值产生 QUALITY_ALERT 事件', 22)
ON CONFLICT (config_key) DO NOTHING;
