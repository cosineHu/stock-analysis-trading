-- V9: 票 M2-05 市场温度计——四维权重注册（config_definitions，用户级 scope）
-- market.temperature.weights：趋势广度/上涨参与度/流动性/投机活跃度四维权重（JSON）。
-- 约定：四键非负数、和 > 0（不要求和为 100，计算时内部归一；子分缺失时其份额剔除重归一）。
-- 值经 SettingResolveQryExe 即时解析（无缓存 → 改即生效）：市场指标为全局数据，
-- 权重是用户级配置——快照以执行用户上下文（盘后管道 = 借用的首个 ACTIVE ADMIN，
-- rerun = 调用管理员）的解析链计算。
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, validation_rule, description, sort)
VALUES ('market.temperature.weights', 'market', 'JSON',
        '{"trendBreadth":25,"advanceParticipation":25,"liquidity":25,"speculation":25}',
        'USER',
        '{"required":["trendBreadth","advanceParticipation","liquidity","speculation"]}',
        '市场温度计四维权重（趋势广度/上涨参与度/流动性/投机活跃度）；非负数、和>0（内部归一）；用户级可调、即时生效',
        11)
ON CONFLICT (config_key) DO NOTHING;
