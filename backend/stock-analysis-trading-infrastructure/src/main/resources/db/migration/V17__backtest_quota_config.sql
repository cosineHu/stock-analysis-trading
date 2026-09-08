-- V17: 票 M4-03 回测 per-user 日配额注册（config_definitions，用户级 scope）
-- quota.backtest.daily：单用户每日可发起的回测任务数上限（/api/backtest 全入口共用）。
-- 值经 SettingResolveQryExe 即时解析（无缓存 → 改即生效）；超限 429（BACKTEST-QUOTA），
-- /api/backtest/status quota 面板同步可见。回测任务为一次性计算不落盘，计数器同为
-- 进程内内存态（随进程重启清零），本注册项仅约束上限口径。
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, validation_rule, description, sort)
VALUES ('quota.backtest.daily', 'backtest', 'INT',
        '10',
        'USER',
        '{"minimum":1,"maximum":1000}',
        '单用户每日回测任务数上限（策略回测/基础回测共用）；超限 429，次日恢复；即时生效',
        12)
ON CONFLICT (config_key) DO NOTHING;
