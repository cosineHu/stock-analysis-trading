-- V20: 票 M4.5-02 挖掘 run 的 PG 索引面（ADR-0007「Java 门房」节）。**文件
-- RunStore（DATA_DIR/research/mining/runs）为 sidecar 原生权威（TSP 原码零改动
-- 直跑的审计/大产物落点，本票不碰文件面），本表为 Java 授权/列表索引**——
-- per-user 隔离、状态机不悬挂（启动恢复）、signature 去重均以此表面承载；
-- PG 行与 RunStore 文件由 Java 编排层双写同步。
--
--   mining_runs：
--     * run_id = 服务端生成 id（varchar(32) hex 形态），PK 即定位面；
--     * status ∈ 9 态：queued/running/cancelling 三未终态 + succeeded/
--       succeeded_with_budget_exhausted/failed/cancelled/interrupted/
--       skipped_prerequisite 六终态（用户故事 6），CHECK fail-closed；终态
--       无出边，迁移白名单在 MiningRunIndexRepository.updateStatus 校验；
--     * source = 发起来源 manual/auto/scheduled（契约枚举由 app 层校验，
--       不设 CHECK）；
--     * signature = 请求指纹（blake2b hex）：per-user + 未终态才算占用
--       （去重查询 spec 决议 Q14，终态 run 不阻塞同参重提交/force 重跑）；
--     * request = 请求快照 jsonb（fail-closed 校验后原样）；summary /
--       artifact_paths = 结果摘要 / 产物路径清单 jsonb，可空（未完成即
--       null——CONTEXT.md「降级点亮」，禁止补零）；写 ?::jsonb 读 ::text
--       （TrackRepository 同款，stringtype=unspecified 连接串）；
--     * user_id 全覆盖：全部用户面读写谓词携带（票03 审查教训），跨用户 →
--       0 行/empty 不泄漏存在性。
--
--   启动恢复（M3/M4 惯例：无进程句柄即无活任务，无条件出清路径）：应用就绪
--   时 queued/running/cancelling 一律置 interrupted（MiningRunIndexStartupRecovery，
--   PipelineScheduler @PostConstruct 恢复同款语义）。
CREATE TABLE mining_runs (
    run_id         VARCHAR(32)  NOT NULL,
    user_id        BIGINT       NOT NULL,
    status         VARCHAR(32)  NOT NULL,
    source         VARCHAR(16)  NOT NULL,
    signature      VARCHAR(64)  NOT NULL,
    request        JSONB        NOT NULL,
    summary        JSONB,
    artifact_paths JSONB,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_mining_runs PRIMARY KEY (run_id),
    CONSTRAINT ck_mining_runs_status CHECK (status IN ('queued', 'running', 'cancelling',
        'succeeded', 'succeeded_with_budget_exhausted', 'failed', 'cancelled',
        'interrupted', 'skipped_prerequisite'))
);

-- 用户列表读路径（分页 created_at DESC）
CREATE INDEX idx_mining_runs_user_created ON mining_runs (user_id, created_at DESC);
-- 提交去重查询（per-user + signature 未终态占用）
CREATE INDEX idx_mining_runs_user_signature ON mining_runs (user_id, signature);
