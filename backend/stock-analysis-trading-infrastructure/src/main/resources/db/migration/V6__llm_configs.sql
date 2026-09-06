-- V6: 票16 设置中心之模型配置（LLM）+ 用量记录（INTEGRATION-PLAN §9.7-A）
-- user_llm_configs：用户多供应商 LLM 配置（生效链第 1/2 层：purpose 级 → 用户默认）。
-- api_key 不入库此表 —— 经票09 user_secrets 加密存储，provider 约定 'llm-config:{id}'。
CREATE TABLE user_llm_configs (
    id            BIGSERIAL PRIMARY KEY,
    user_id       BIGINT       NOT NULL,
    name          VARCHAR(64)  NOT NULL,
    provider_type VARCHAR(32)  NOT NULL,             -- openai_compatible / dashscope / deepseek / kimi / glm / minimax / ollama
    base_url      VARCHAR(255),                      -- 建库时经领域校验归一（缺失时填供应商默认值）
    model_name    VARCHAR(64)  NOT NULL,
    params        JSONB,                             -- temperature 等调用参数（透传，不深校验）
    purpose       VARCHAR(32)  NOT NULL DEFAULT 'DEFAULT',  -- EXPERT_ANALYSIS / RESEARCH_AGENT / REPORT / DEFAULT
    enabled       BOOLEAN      NOT NULL DEFAULT true,
    is_default    BOOLEAN      NOT NULL DEFAULT false,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (user_id, name)
);

CREATE INDEX idx_user_llm_configs_user ON user_llm_configs (user_id);

-- ai_usage_logs：LLM 调用流水（票16 AC5：user/model/purpose/tokens/latency）。
-- tokens 列可空 —— 上游不回 usage 时如实记 NULL，不臆造。
CREATE TABLE ai_usage_logs (
    id                BIGSERIAL PRIMARY KEY,
    user_id           BIGINT,
    provider_type     VARCHAR(32),
    model_name        VARCHAR(64),
    purpose           VARCHAR(32),
    prompt_tokens     INT,
    completion_tokens INT,
    total_tokens      INT,
    latency_ms        BIGINT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_ai_usage_logs_user ON ai_usage_logs (user_id, created_at DESC);

-- SYSTEM 公共模型（生效链第 3 层）注册项：scope=SYSTEM，经 user_config_values(user_id=0) 覆盖。
-- 系统级 api key 不走配置链 —— 沿票04 契约 = env AI_API_KEY。
INSERT INTO config_definitions (config_key, category, value_type, default_value, scope, description, sort)
VALUES
    ('llm.system.base-url', 'llm', 'STRING', '', 'SYSTEM',
     'SYSTEM 公共模型 OpenAI 兼容根地址（…/v1）；留空回退 env AI_BASE_URL（票04 契约）', 30),
    ('llm.system.model-name', 'llm', 'STRING', 'gpt-4.1-mini', 'SYSTEM',
     'SYSTEM 公共模型名称；系统级 api key = env AI_API_KEY（票04 契约）', 31)
ON CONFLICT (config_key) DO NOTHING;
