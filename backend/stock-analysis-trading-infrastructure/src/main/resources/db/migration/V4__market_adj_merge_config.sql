-- V4: 票14 复权双源合并——差异告警阈值注册（config_definitions）
-- market.adj-merge.threshold-bps：fuyao vs TickFlow 复权因子差异告警阈值（基点），
-- 10 = 0.1%（默认）。每次同步运行时经 SettingResolveQryExe 即时解析（无缓存 → 改即生效）。
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, description, sort)
VALUES ('market.adj-merge.threshold-bps', 'market', 'INT', '10', 'SYSTEM',
        '复权因子双源(fuyao/TickFlow)差异告警阈值，单位基点（10 = 0.1%）；差异超过即产生告警事件',
        10)
ON CONFLICT (config_key) DO NOTHING;
