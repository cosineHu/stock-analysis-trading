-- V7: 票17 设置中心之推送渠道 + 事件路由（INTEGRATION-PLAN §9.7-B）
-- notification_channels：用户推送渠道（飞书/企微/邮件/通用 webhook）。
-- 敏感字段（飞书签名 secret / smtp 密码 / 通用 webhook 头密钥）不入本表明文 ——
-- 整体作为一个 JSON secret 经票09 user_secrets 加密存储，provider 约定 'notify-channel:{id}'，
-- config JSONB 内仅保存 "secret_ref":"notify-channel:{id}" 引用 + 非敏感字段。
CREATE TABLE notification_channels (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT      NOT NULL,
    channel_type VARCHAR(32) NOT NULL,             -- feishu_webhook / wecom_webhook / email / generic_webhook
    name        VARCHAR(64) NOT NULL,
    config      JSONB       NOT NULL,             -- 非敏感字段 + secret_ref（schema 见 domain ChannelType，fail-closed）
    enabled     BOOLEAN     NOT NULL DEFAULT true,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, name)
);

CREATE INDEX idx_notification_channels_user ON notification_channels (user_id);

-- notification_routes：事件类型 → 渠道集合（单事件可命中多渠道）+ throttle 聚合 + 免打扰时段。
-- quiet_start/quiet_end 均为 NULL = 不启用免打扰；start >= end 视为跨午夜窗口（如 22:00-07:00）。
CREATE TABLE notification_routes (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT      NOT NULL,
    event_type  VARCHAR(32) NOT NULL,             -- MONITOR_HIT / ABNORMAL / REPORT_READY / BACKTEST_DONE / SYSTEM
    channel_ids BIGINT[]    NOT NULL,
    throttle_sec INT        NOT NULL DEFAULT 0,   -- 窗口内重复事件聚合（0 = 不节流）
    quiet_start TIME NULL,
    quiet_end   TIME NULL,
    enabled     BOOLEAN     NOT NULL DEFAULT true,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, event_type)
);

CREATE INDEX idx_notification_routes_user ON notification_routes (user_id);
CREATE INDEX idx_notification_routes_event ON notification_routes (event_type);
