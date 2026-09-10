-- V30: 票 M9-06 Web Push（VAPID）渠道后端（INTEGRATION-PLAN §11.3）。
--
-- push_subscriptions：浏览器 Service Worker 推送订阅（per-user，一台设备一行）。
-- endpoint 是推送服务（FCM/Mozilla autopush 等）签发的投递地址（RFC 8030），全局唯一
-- ——UNIQUE(endpoint)：同设备重复 subscribe 幂等 upsert；换账号登录时归属随最后一次
-- subscribe 转移（user_id 覆盖写，唯一键冲突分支）。p256dh/auth 为浏览器交付的
-- RFC 8291 密钥材料（keys.p256dh = P-256 未压缩点 65B；keys.auth = 16B 认证密钥），
-- 均为 base64url 无填充串。设备密钥非「用户主动托付的账号级机密」（丢即重订阅，
-- 无恢复语义），不升 user_secrets 加密面（票09 口径之外的公开密钥材料）。
CREATE TABLE push_subscriptions (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT        NOT NULL,
    endpoint    VARCHAR(1000) NOT NULL,             -- RFC 8030 推送服务投递地址（https）
    p256dh      VARCHAR(200)  NOT NULL,             -- 浏览器 ECDH P-256 公钥（base64url）
    auth        VARCHAR(200)  NOT NULL,             -- 认证密钥 16B（base64url）
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    UNIQUE (endpoint)
);

CREATE INDEX idx_push_subscriptions_user ON push_subscriptions (user_id);

-- 渠道定义面扩展：web_push 进 M3 渠道类型枚举（domain ChannelType 同步加枚举常量）。
-- V26 的 report.subscribe.channels 合法值集是正则枚举（INSERT ... ON CONFLICT DO
-- NOTHING 不会重放），此处 UPDATE 宽化 + 描述同步，用户即可选 web_push 作为日报
-- 渠道偏好（值经 SettingResolveQryExe 即时解析，ReportNotifyExe 按 ChannelType 外推）。
UPDATE config_definitions
SET validation_rule = '{"type":"string","pattern":"^(web|feishu_webhook|wecom_webhook|generic_webhook|email|web_push)(,(web|feishu_webhook|wecom_webhook|generic_webhook|email|web_push))*$"}',
    description = '日报推送渠道类型偏好（逗号分隔多选：web=仅站内不外推；feishu_webhook/wecom_webhook/generic_webhook/email/web_push 与推送渠道类型枚举同集，web_push=手机通知栏 VAPID 推送）；即时生效'
WHERE config_key = 'report.subscribe.channels';
