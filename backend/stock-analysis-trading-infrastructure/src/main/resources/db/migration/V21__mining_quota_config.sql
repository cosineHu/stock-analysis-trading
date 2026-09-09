-- V21: 票 M4.5-03 挖掘 per-user 日配额注册（config_definitions，用户级 scope；
-- 对照 V17 quota.backtest.daily 同款注册面）。quota.mining.daily：单用户每日可
-- 发起的挖掘 run 数上限（POST /api/backtest/mining/runs 与 /auto 全入口共用——
-- /auto 初筛最终也归同一条 submit 链）。值经 SettingResolveQryExe 即时解析
-- （无缓存 → 改即生效）；超限 429（MINING-QUOTA，MiningQuotaService）。
-- 挖掘 run 计数器同为进程内内存态（随进程重启清零；PG mining_runs 索引行才是
-- 跨重启事实面，启动恢复 interrupted 不回吐配额），本注册项仅约束上限口径。
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, validation_rule, description, sort)
VALUES ('quota.mining.daily', 'mining', 'INT',
        '5',
        'USER',
        '{"minimum":1,"maximum":100}',
        '单用户每日挖掘 run 数上限（manual/auto 共用）；超限 429，次日恢复；即时生效',
        13)
ON CONFLICT (config_key) DO NOTHING;
