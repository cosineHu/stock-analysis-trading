-- V37: 策略守护（Guardian）地基两件：run PG 索引面 + 守护配置 5 键注册。
-- 判定/档案语义（状态机、三态门、checks 滚动）在 Java app 层与
-- user_data/strategy_guardian/ JSON 档案（.scratch/guardian/spec.md 关键
-- 决定 14 的持久化分界）；本表只承载 run 的授权/列表/单飞索引，双写模型
-- 头注同 V20__mining_runs.sql。
--
--   guardian_runs：
--     * run_id = 服务端生成 32 hex，PK 定位面（同 mining_runs）；
--     * status ∈ 6 态：queued/running/cancelling 三未终态 + succeeded/
--       failed/cancelled/interrupted 四终态中三（无
--       succeeded_with_budget_exhausted / skipped_prerequisite——上游
--       guardian runtime 只产 "succeeded"，spec 关键决定 2 收窄）；CHECK
--       fail-closed，转移白名单在 GuardianRunRegistry 校验；
--     * source = manual / scheduled（契约枚举由 app 层校验）；
--     * signature = 请求指纹（数据面 + 档案 digest，guardian-data-v1）：
--       scheduled 路径按未终态去重用；手动路径恒 force 不查此键；
--     * request / summary = 请求快照 / 运行汇总 jsonb（summary 未完成即
--       null——「降级点亮」禁止补零）；写 ?::jsonb 读 ::text；
--     * user_id 全覆盖：全部用户面读写谓词携带，跨用户 → 0 行不泄漏存在性。
--
--   启动恢复：应用就绪时 queued/running/cancelling 一律置 interrupted
--   （GuardianRunRegistry 启动钩子，MiningRunIndexStartupRecovery 同款语义）。
CREATE TABLE guardian_runs (
    run_id     VARCHAR(32)  NOT NULL,
    user_id    BIGINT       NOT NULL,
    status     VARCHAR(16)  NOT NULL,
    source     VARCHAR(16)  NOT NULL,
    signature  VARCHAR(64)  NOT NULL,
    request    JSONB        NOT NULL,
    summary    JSONB,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    error      TEXT,
    CONSTRAINT pk_guardian_runs PRIMARY KEY (run_id),
    CONSTRAINT ck_guardian_runs_status CHECK (status IN ('queued', 'running',
        'cancelling', 'succeeded', 'failed', 'cancelled', 'interrupted'))
);

CREATE INDEX idx_guardian_runs_user_created ON guardian_runs (user_id, created_at DESC);
-- scheduled 路径的同指纹未终态去重查询
CREATE INDEX idx_guardian_runs_user_signature ON guardian_runs (user_id, signature);

-- 守护配置 5 键（config_definitions，SYSTEM scope——全局单份，上游存全局
-- preferences.json 的同语义；值经 SettingResolveQryExe 即时解析改即生效）。
-- watch/retire 用 STRING 承载（ConfigValueType 无 FLOAT；开闭区间与联动重置
-- 的细粒度校验在 GuardianConfigRules fail-closed 完成，注册表规则仅整定）：
--
--   guardian.schedule_enabled    BOOL   'false'：每日自动复验总开关
--   guardian.watch_pct           STRING '0.2'  观察阈值，合法域 (0,1)
--   guardian.retire_pct          STRING '0.5'  退役阈值，合法域 (0,1] 且 > watch
--   guardian.k_max               INT    '4'    复验窗口最大段数，[2,4]
--   guardian.lab_mined_slot_limit INT   '10'   活跃 mined_ 策略名额上限，[0,50]，0=不限
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, validation_rule, description, sort)
VALUES
  ('guardian.schedule_enabled', 'guardian', 'BOOL', 'false', 'SYSTEM', NULL,
   '策略守护每日自动复验开关（盘后管道成功后触发；关闭则仅手动复验）', 20),
  ('guardian.watch_pct', 'guardian', 'STRING', '0.2', 'SYSTEM',
   '{"exclusiveMinimum":0,"exclusiveMaximum":1}',
   '守护观察阈值：目标指标相对基线退化超过此比例 → watch；watch ≥ retire 时双双回默认', 21),
  ('guardian.retire_pct', 'guardian', 'STRING', '0.5', 'SYSTEM',
   '{"exclusiveMinimum":0,"maximum":1}',
   '守护退役阈值：退化超过此比例 → retired；必须大于 watch_pct，联动重置回 0.2/0.5', 22),
  ('guardian.k_max', 'guardian', 'INT', '4', 'SYSTEM',
   '{"minimum":2,"maximum":4}',
   '复验窗口最大段数（2~4）；数据窗不足时段数自动向下收敛，切不出即 skipped', 23),
  ('guardian.lab_mined_slot_limit', 'guardian', 'INT', '10', 'SYSTEM',
   '{"minimum":0,"maximum":50}',
   '活跃 mined_ 策略名额上限（0=不限）；发布挖掘策略超名额 → 409，候选留待位', 24)
ON CONFLICT (config_key) DO NOTHING;
