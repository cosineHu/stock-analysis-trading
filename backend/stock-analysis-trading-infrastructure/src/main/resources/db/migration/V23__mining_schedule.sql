-- V23: 票 M4.5 遗留顺路——挖掘周度调度配置（mining_schedule 单行表，系统级）。
-- TSP preferences.get/set_mining_schedule 的持久面对偶（app/services/preferences.py）：
-- 前端 MiningWorkbench「周度自动挖掘」设置面板经 PATCH /api/backtest/mining/config
-- 保存三键（enabled/weekday/budget_profile），GET /config 读回合并静态门槛面。
-- weekday 合法域 0..4（周一..周五，TSP api/mining.py ge=0 le=4 同域）；预算档仅
-- balanced/strict（TSP MiningSchedulePatch Literal 同域——exploratory 不入调度）。
-- 单行约束（id=1）：全系统一份调度配置，非用户级（区别 config_definitions 的
-- USER scope——周度自动挖掘是全系统任务）。
-- **deviation（登记 docs/m4p5-mining-sidecar-deviations.md）**：周度自动触发的
-- 调度器消费面未实现（票05 裁量「auto 周度自动触发不带」）——本表先承载存储与
-- 设置面板读写，enabled=true 保存后不自动发起，调度消费归后续票。
CREATE TABLE mining_schedule (
    id             SMALLINT     NOT NULL DEFAULT 1,
    enabled        BOOLEAN      NOT NULL DEFAULT FALSE,
    weekday        SMALLINT     NOT NULL DEFAULT 4,
    budget_profile VARCHAR(16)  NOT NULL DEFAULT 'balanced',
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_mining_schedule PRIMARY KEY (id),
    CONSTRAINT ck_mining_schedule_singleton CHECK (id = 1),
    CONSTRAINT ck_mining_schedule_weekday CHECK (weekday BETWEEN 0 AND 4),
    CONSTRAINT ck_mining_schedule_profile CHECK (budget_profile IN ('balanced', 'strict'))
);

INSERT INTO mining_schedule (id) VALUES (1);
