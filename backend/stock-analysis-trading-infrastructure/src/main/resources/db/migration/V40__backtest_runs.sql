-- V40: M14-P1 回测运行留痕（docs/m14-backtest-history-design.md 票一）。
-- 内存注册表 BacktestJobRegistry 是移植 TSP 的忠实语义（TTL 300s + 完成留存
-- 上限 16 条、不落盘），但本仓是多端工作台：重启即全丢、无「跑过哪些」历史。
-- 本表承载运行摘要留痕——明细（equity/trades 曲线）不落，参数可复现
-- （request_json），「摘要入史、明细重跑」为界。
--
--   backtest_runs：
--     * run_key = BacktestJobRegistry.jobKey（user 维度前置 md5 前 12 hex）；
--       同参强制重跑会产生同 key 多行（历史 append-only，不覆盖）；
--     * status ∈ SUCCEEDED/FAILED/CANCELLED（PipelineJobStore 大写惯例）；
--       取消如实入史不伪装成功；配额拒绝（未执行）不入史；
--     * start_date/end_date 可空——失败任务窗口可能未解析，null = 未知如实；
--     * metrics_json = SimStats 摘录（statsPayload 结构化，不含曲线）；
--     * data_revisions_json = 任务创建时日K世代戳——换届不删不改历史，读侧
--       对账当前世代标 data_stale（与 registry 换代作废对偶，历史不追溯作废）；
--     * 有界历史：每用户保留最近 50 条（写入侧 trim，超出删最旧）；
--     * 用户隔离：全部读谓词携带 user_id，跨用户查无此条不泄漏存在性。
CREATE TABLE backtest_runs (
    id                  BIGSERIAL    NOT NULL,
    run_key             VARCHAR(32)  NOT NULL,
    user_id             BIGINT       NOT NULL,
    request_json        JSONB        NOT NULL,
    strategy_id         VARCHAR(100) NOT NULL,
    start_date          DATE,
    end_date            DATE,
    status              VARCHAR(16)  NOT NULL,
    error_summary       TEXT,
    duration_ms         BIGINT,
    metrics_json        JSONB,
    data_revisions_json JSONB,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_backtest_runs PRIMARY KEY (id),
    CONSTRAINT ck_backtest_runs_status
        CHECK (status IN ('SUCCEEDED', 'FAILED', 'CANCELLED'))
);

-- 列表读路径（本人 runs 倒序）
CREATE INDEX idx_backtest_runs_user_created ON backtest_runs (user_id, created_at DESC);
