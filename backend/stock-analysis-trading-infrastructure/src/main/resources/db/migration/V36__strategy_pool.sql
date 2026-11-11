-- V36: 策略池 v2（TSP v0.3.35 回移，docs/upstream/drift-review-2026-11-11.md 遗留项）。
--
-- 上游 services/strategy_pool.py：池（参与扫描的策略 ID 有序列表，纯顺序语义）与
-- 策略库元数据（按策略 ID 的库级属性：自定义分组/归档标记/加入时间）为单用户
-- JSON 文件（user_data/strategy_pool.json），全量读写 + revision 乐观锁。
-- 本仓多用户体系 → per-user 单行状态表（jsonb 三段与上游文件结构一一对应，
-- 全量替换写模型忠实保留；分组/池/meta 的操作几乎全为整体替换，不规范化拆表）。
--
--   groups：[{id, name}] 有序（展示顺序，reorder 整组重排）；
--   pool：策略 ID 有序列表（顺序即池顺序；上游 _MAX_POOL=500）；
--   meta：{strategy_id: {group, archived, archived_at, added_at}}（上游 _MAX_META=2000）；
--   revision：每次写 +1（前端 latestSnapshot 丢弃旧响应；expected_revision 乐观锁）。
--
-- 迁移链省略（登记偏差）：上游从 ui_prefs.strategy_pool 影子与 v1 文件种子迁移，
-- 本仓无偏好影子面与 v1 历史文件——空池起步；vendor 前端 maybeUploadLegacy 会把
-- localStorage 旧池经 PUT /entries only_if_empty=true 上载，降级链由前端影子闭环。
CREATE TABLE strategy_pool_state (
    user_id    BIGINT      NOT NULL,
    revision   BIGINT      NOT NULL DEFAULT 0,
    groups     JSONB       NOT NULL DEFAULT '[]'::jsonb,
    pool       JSONB       NOT NULL DEFAULT '[]'::jsonb,
    meta       JSONB       NOT NULL DEFAULT '{}'::jsonb,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_strategy_pool_state PRIMARY KEY (user_id)
);
