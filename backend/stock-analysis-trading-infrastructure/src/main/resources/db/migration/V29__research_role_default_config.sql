-- V29: 票 M8-04 投研角色库默认角色注册（config_definitions，用户级 scope；V26 报告
-- 订阅键同款 INSERT ... ON CONFLICT 注册面）。research.role.default 是设置中心的
-- 用户偏好数据面：研究会话创建请求显式携带 role_id 时以请求为准（app 层
-- ResearchRoles 六值枚举校验，未知 id 400 AGENT-001）；未携带时前端以 resolved 值
-- 做角色下拉初始选中。六值：neutral=默认 / value=价值投资 / momentum=短线情绪 /
-- risk=风控审查 / industry=产业研究 / macro=宏观。
--
-- 读写面：设置中心通用用户配置端点即生效（M1/M3 先例，零新增端点）——
--   PUT    /api/settings/user/research.role.default   body {"value":"value"}
--   GET    /api/settings/resolved/research.role.default   → {value, source}
--   DELETE /api/settings/user/research.role.default       → 回落 default 'neutral'
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, validation_rule, description, sort)
VALUES
    ('research.role.default', 'research', 'STRING',
     'neutral',
     'USER',
     '{"enum":["neutral","value","momentum","risk","industry","macro"]}',
     '研究 Agent 默认投研角色（neutral=默认/value=价值投资/momentum=短线情绪/risk=风控审查/industry=产业研究/macro=宏观）；创建会话未指定 role_id 时前端下拉的初始选中',
     42)
ON CONFLICT (config_key) DO NOTHING;
