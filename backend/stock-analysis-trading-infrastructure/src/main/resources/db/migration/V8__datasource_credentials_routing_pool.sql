-- V8: 票18 设置中心之数据源凭证 + 能力探测（INTEGRATION-PLAN §9.7-C）
-- user_data_sources：用户自有金融数据源凭证登记（tickflow/fuyao）。
-- api key 不在本表 —— 经票09 user_secrets 加密存储，provider 约定 'datasource:{id}'；
-- capabilities JSONB 只能由 probe 端点按档位探测后回写（手工不可写）。
CREATE TABLE user_data_sources (
    id           BIGSERIAL PRIMARY KEY,
    user_id      BIGINT      NOT NULL,
    provider     VARCHAR(32) NOT NULL,             -- tickflow / fuyao（domain DataSourceType fail-closed）
    name         VARCHAR(64) NOT NULL,
    tier         VARCHAR(32),                      -- tickflow: none/free/starter/pro/expert；fuyao: standard
    capabilities JSONB,                            -- probe 回写：{valid, tier, capabilities:[...]} / {valid:false, error}
    enabled      BOOLEAN     NOT NULL DEFAULT true,
    donated      BOOLEAN     NOT NULL DEFAULT false,  -- opt-in 捐入全局池标记（sys_data_source_pool.donated_by 回指）
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, name)
);

CREATE INDEX idx_user_data_sources_user ON user_data_sources (user_id);

-- user_dataset_routing：用户级数据集路由偏好（仅影响用户触发的按需取数）。
-- 与票11 全局能力路由矩阵（domain ProviderRouting，纯只读）并存：
-- 未设置的 dataset 落回全局矩阵主源，全局矩阵永不被用户偏好修改。
CREATE TABLE user_dataset_routing (
    id        BIGSERIAL PRIMARY KEY,
    user_id   BIGINT      NOT NULL,
    dataset   VARCHAR(32) NOT NULL,                -- domain DataSet 枚举名（DAILY_KLINE/SNAPSHOT/...）
    provider  VARCHAR(32) NOT NULL,                -- TICKFLOW / FUYAO
    priority  INT         NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, dataset)
);

CREATE INDEX idx_user_dataset_routing_user ON user_dataset_routing (user_id);

-- sys_data_source_pool：SYSTEM 公共凭证池（§9.7-C：全局管道只消费本池/env，绝不碰用户凭证）。
-- 密文列与 user_secrets 同构（AES-256-GCM：ciphertext+iv+auth_tag+key_version）。
-- 来源：用户 opt-in 捐赠（donated_by 回指贡献者，登记贡献标记）或管理员录入。
-- 管理员列表只读元数据（不回密文列；解密仅在全局管道取 key 的瞬间发生）。
CREATE TABLE sys_data_source_pool (
    id          BIGSERIAL PRIMARY KEY,
    provider    VARCHAR(32) NOT NULL,              -- tickflow / fuyao
    label       VARCHAR(64),                       -- 来源描述（如捐赠源名）
    ciphertext  BYTEA,                             -- 池内加密凭证（捐赠的 key 或管理员录入）
    iv          BYTEA,
    auth_tag    BYTEA,
    key_version INT        DEFAULT 1,
    donated_by  BIGINT,                            -- 贡献者 user_id（管理员录入为 NULL）
    enabled     BOOLEAN    DEFAULT true,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_sys_data_source_pool_provider ON sys_data_source_pool (provider, enabled);
