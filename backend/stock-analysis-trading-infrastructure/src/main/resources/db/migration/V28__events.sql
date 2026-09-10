-- V28（票 M8-01，spec Q2/Q6 + 票04 协调）：事件域两表 + reports 结构化结论预留
-- + agent_sessions 角色列（V28 统一建——票04 零迁移）。
CREATE TABLE events (
    id          VARCHAR(64) PRIMARY KEY,
    kind        VARCHAR(32) NOT NULL CHECK (kind IN ('earnings_window', 'manual')),
    title       VARCHAR(200) NOT NULL,
    start_date  DATE NOT NULL,
    end_date    DATE NOT NULL,
    scope       VARCHAR(64),
    source      VARCHAR(16) NOT NULL CHECK (source IN ('rule', 'manual')),
    note        TEXT,
    created_by  BIGINT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_events_window CHECK (end_date >= start_date)
);

CREATE INDEX idx_events_window ON events (start_date, end_date);

CREATE TABLE event_analyses (
    id          BIGSERIAL PRIMARY KEY,
    event_id    VARCHAR(64) NOT NULL REFERENCES events (id) ON DELETE CASCADE,
    verdict     JSONB NOT NULL,          -- {direction,intensity,beneficiary_sectors,adverse_sectors,logic_chain,risk_notice}
    provenance  JSONB NOT NULL,          -- §10.7 五元组 {data_coverage,confidence,generated_at,model,risk_notice}
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_event_analyses_event UNIQUE (event_id)   -- 幂等复用（M5 reports 同款）
);

-- 知识库雏形元数据预留（spec Q6：结构先行零页面——结构化结论字段全 NULL 容忍）
ALTER TABLE reports ADD COLUMN conclusion JSONB;

-- 研究角色库落库列（票 M8-04：role_id 缺省 neutral；六值校验归 app 层枚举）
ALTER TABLE agent_sessions ADD COLUMN role_id VARCHAR(16);
