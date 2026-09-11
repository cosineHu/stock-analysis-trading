-- V31: M10a App 端前置（INTEGRATION-PLAN §11.5，票01 token 认证 + 票02 设备推送注册）。
--
-- auth_tokens：App 端 token 认证的设备绑定 refresh 凭据（per-user 每台设备一行）。
-- access 走无状态 JWT（HS256，app.token.jwt-secret，30min），本表只承载 refresh 面：
--   refresh_token_hash = 原文（opaque 256bit 随机）的 SHA-256 十六进制（64 字符定长）——
--   原文绝不落库（§9.4 密钥材料不入留证面）。UNIQUE(user_id, device_id)：一设备一行，
--   轮换（refresh）即原行覆盖新 hash（旧 refresh 立即失配 = 防重放），同设备重登录
--   同样覆盖；吊销（单设备/全部）置 REVOKED，Bearer 过滤器逐请求核对 ACTIVE 行，
--   吊销即刻生效（不等 access 自然过期）。ROTATED 保留于状态机（轮换语义标注位，
--   当前行覆盖写不驻留——驻留会撞设备唯一键）。
--   device_id 由客户端自产（安装维度稳定标识，如 ANDROID_ID），user 内唯一。
CREATE TABLE auth_tokens (
    id                 BIGSERIAL PRIMARY KEY,
    user_id            BIGINT       NOT NULL,
    device_id          VARCHAR(64)  NOT NULL,
    device_name        VARCHAR(100),
    refresh_token_hash CHAR(64)     NOT NULL,
    status             VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE'
                       CONSTRAINT ck_auth_tokens_status
                       CHECK (status IN ('ACTIVE', 'ROTATED', 'REVOKED')),
    last_seen_at       TIMESTAMPTZ  DEFAULT now(),
    created_at         TIMESTAMPTZ  DEFAULT now(),
    UNIQUE (user_id, device_id)
);

CREATE INDEX idx_auth_tokens_user ON auth_tokens (user_id);
CREATE INDEX idx_auth_tokens_hash ON auth_tokens (refresh_token_hash);

-- device_tokens：App 推送注册（极光聚合 M10b 实接，本期先落库面）。
-- UNIQUE(user_id, platform, channel)：同设备通道重复注册幂等 upsert
--（token 刷新/app_version 升级覆盖写）。token 为厂商/聚合通道的设备 registration
-- id（推送服务交付的公开投递标识，丢即重注册），不升 user_secrets 加密面
--（V30 push_subscriptions 同口径）。
CREATE TABLE device_tokens (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT       NOT NULL,
    platform    VARCHAR(16)  NOT NULL,
    channel     VARCHAR(32)  NOT NULL,
    token       TEXT         NOT NULL,
    app_version VARCHAR(32),
    status      VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_at  TIMESTAMPTZ  DEFAULT now(),
    updated_at  TIMESTAMPTZ  DEFAULT now(),
    UNIQUE (user_id, platform, channel)
);

CREATE INDEX idx_device_tokens_user ON device_tokens (user_id);

-- 渠道定义面宽化：android_vendor 进 M3 渠道类型枚举（domain ChannelType 同步加
-- ANDROID_VENDOR，M10a 仅枚举占位——分发 Gateway M10b 实接，无网关静默跳过）。
-- report.subscribe.channels 合法值集是正则枚举（INSERT ... ON CONFLICT DO NOTHING
-- 不会重放），此处 UPDATE 宽化 + 描述同步（V30 web_push 同款先例）。
UPDATE config_definitions
SET validation_rule = '{"type":"string","pattern":"^(web|feishu_webhook|wecom_webhook|generic_webhook|email|web_push|android_vendor)(,(web|feishu_webhook|wecom_webhook|generic_webhook|email|web_push|android_vendor))*$"}',
    description = '日报推送渠道类型偏好（逗号分隔多选：web=仅站内不外推；feishu_webhook/wecom_webhook/generic_webhook/email/web_push 与推送渠道类型枚举同集，web_push=手机通知栏 VAPID 推送，android_vendor=App 厂商通道（M10b 网关实接前静默跳过））；即时生效'
WHERE config_key = 'report.subscribe.channels';
