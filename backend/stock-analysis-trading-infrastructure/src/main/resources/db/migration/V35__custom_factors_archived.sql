-- V35: 因子归档（TSP v0.3.35 回移，docs/upstream/drift-review-2026-11-11.md §三-1）。
--
-- 上游 api/factors.py _set_factor_archived：可逆标记位，只影响因子库/选择器可见性，
-- 不注销注册表——已引用该因子的策略/信号/评分列照常计算（与 status 生命周期正交：
-- retired 是终态停用，archived 是展示层归档，恢复不改 status）。
-- 存量行缺省 FALSE（未归档），archived_at 归档时间戳（恢复置 NULL）。
ALTER TABLE custom_factors ADD COLUMN archived BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE custom_factors ADD COLUMN archived_at TIMESTAMPTZ NULL;
