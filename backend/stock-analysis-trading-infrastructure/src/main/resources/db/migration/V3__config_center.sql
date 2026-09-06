-- V3: 配置中心（§9.3/§9.7）——注册表 + 用户值 + 用户密钥
CREATE TABLE config_definitions (
    config_key      VARCHAR(128) PRIMARY KEY,
    category        VARCHAR(64)  NOT NULL,            -- llm / notify / datasource / quota / market ...
    value_type      VARCHAR(16)  NOT NULL,            -- STRING / INT / BOOL / JSON
    default_value   TEXT,
    scope           VARCHAR(16)  NOT NULL DEFAULT 'USER',  -- SYSTEM / USER / READONLY
    validation_rule TEXT,                              -- JSON schema 片段（MVP 为形状校验）
    description     TEXT,
    sort            INT          NOT NULL DEFAULT 0
);

-- 用户覆盖值；user_id = 0 为 SYSTEM 全局层（约定，§9.3 优先级链的 SYSTEM 覆盖）
CREATE TABLE user_config_values (
    user_id     BIGINT       NOT NULL,
    config_key  VARCHAR(128) NOT NULL,
    value       JSONB        NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, config_key)
);

-- 用户密钥（AES-256-GCM 密文；主密钥 env 注入不入库，§9.4/§12.2）
CREATE TABLE user_secrets (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT       NOT NULL,
    provider    VARCHAR(64)  NOT NULL,                -- tickflow / fuyao / llm:openai / ...
    ciphertext  BYTEA        NOT NULL,
    iv          BYTEA        NOT NULL,
    auth_tag    BYTEA        NOT NULL,
    key_version INT          NOT NULL DEFAULT 1,      -- 主密钥轮换预留（§12.2）
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (user_id, provider)
);

CREATE INDEX idx_config_definitions_category ON config_definitions (category, sort);
CREATE INDEX idx_user_secrets_user ON user_secrets (user_id);
