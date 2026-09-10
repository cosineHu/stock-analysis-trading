-- V27（票 M6-04，spec Q7）：研究 Agent 会话产物级持久化——PG 单一事实源，
-- AgentScope 侧仅进程内状态（不引 RedisAgentStateStore，M5 裁决沿袭）。
CREATE TABLE agent_sessions (
    id          VARCHAR(32) PRIMARY KEY,
    user_id     BIGINT NOT NULL,
    title       VARCHAR(200),
    key_source  VARCHAR(16),           -- fuyao 密钥来源 user|system|null（「系统通道」徽标数据面）
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_agent_sessions_user ON agent_sessions (user_id, created_at DESC);

CREATE TABLE agent_messages (
    id                BIGSERIAL PRIMARY KEY,
    session_id        VARCHAR(32) NOT NULL REFERENCES agent_sessions (id) ON DELETE CASCADE,
    turn              INT NOT NULL DEFAULT 1,
    role              VARCHAR(16) NOT NULL CHECK (role IN ('user', 'assistant')),
    content           TEXT NOT NULL,
    tool_calls        JSONB,           -- [{id,name,status}]（assistant 消息附带的工具调用轨迹）
    prompt_tokens     INT,
    completion_tokens INT,
    total_tokens      INT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_agent_messages_session ON agent_messages (session_id, id);
