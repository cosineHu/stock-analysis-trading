-- V2: 用户表（§9.2/§9.4）
-- 注册/登录/会话（票06）；配置中心与密钥表在后续迁移（票09）
CREATE TABLE users (
    id              BIGSERIAL PRIMARY KEY,
    username        VARCHAR(64)  NOT NULL UNIQUE,
    password_hash   VARCHAR(100) NOT NULL,             -- BCrypt
    nickname        VARCHAR(64),
    role            VARCHAR(16)  NOT NULL DEFAULT 'USER',   -- ADMIN / USER
    status          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE', -- ACTIVE / DISABLED
    failed_attempts INT          NOT NULL DEFAULT 0,
    locked_until    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_users_role ON users (role);
