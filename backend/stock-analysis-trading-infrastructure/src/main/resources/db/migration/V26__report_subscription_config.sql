-- V26: 票 M5-05 AI 日报订阅两键注册（config_definitions，用户级 scope；V21/V22 同款
-- INSERT ... ON CONFLICT 注册面）。报告落库成功后 ReportNotifyExe 按「订阅用户集合 ×
-- 渠道类型偏好」尽力而为推送（实际渠道实例仍由 notification_routes 的 REPORT_READY
-- 路由承载，M3 分发面复用不重造；本两键只回答「是否推 / 愿意收哪些渠道类型」）：
--
--   report.subscribe.enabled   BOOL   default 'false'：日报推送总开关（显式 opt-in）。
--                              订阅集合按 user_config_values 显式 true 行查询（不做
--                              SYSTEM 层全局放量——防误配一层覆盖轰炸全用户）；
--   report.subscribe.channels  STRING default 'web'：渠道类型偏好，逗号分隔多选。
--                              合法值集 = web（仅站内报告页阅读，不外推——V24 日报为
--                              系统级产物全登录用户可读）+ M3 渠道枚举 ChannelType
--                              （feishu_webhook / wecom_webhook / generic_webhook /
--                              email）。值经 SettingResolveQryExe 即时解析（无缓存 →
--                              改即生效）；解析面未知值 WARN 丢弃不阻断（推送为尽力
--                              而为面：偏好 fail-open，投递仍走路由 fail-closed）。
--
-- 读写面：设置中心通用用户配置端点即生效（M1/M3 先例，零新增端点）——
--   PUT    /api/settings/user/report.subscribe.enabled   body {"value":"true"}
--   PUT    /api/settings/user/report.subscribe.channels  body {"value":"feishu_webhook,email"}
--   GET    /api/settings/resolved/report.subscribe.enabled   → {value, source}
--   DELETE /api/settings/user/report.subscribe.enabled       → 退订（回落 default 'false'）
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, validation_rule, description, sort)
VALUES
    ('report.subscribe.enabled', 'report', 'BOOL',
     'false',
     'USER',
     '{"enum":["true","false"]}',
     'AI 日报推送订阅开关（盘前/午盘/盘后报告落库后推送；实际渠道需配置 notification_routes 的 REPORT_READY 路由）；即时生效',
     40),
    ('report.subscribe.channels', 'report', 'STRING',
     'web',
     'USER',
     '{"type":"string","pattern":"^(web|feishu_webhook|wecom_webhook|generic_webhook|email)(,(web|feishu_webhook|wecom_webhook|generic_webhook|email))*$"}',
     '日报推送渠道类型偏好（逗号分隔多选：web=仅站内不外推；feishu_webhook/wecom_webhook/generic_webhook/email 与推送渠道类型枚举同集）；即时生效',
     41)
ON CONFLICT (config_key) DO NOTHING;
