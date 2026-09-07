-- V13: 票 M3-03 监控规则持久化（api-contract §2.7 MonitorRule 全形状）。语义
-- 镜像 TSP app/strategy/monitor_rules.py（port-trace 同票登记）：TSP 以
-- data/user_data/monitor_rules/{id}.json 一对象一文件存储 → 本侧上收为 PG 单表，
-- rule 列承载完整规则 jsonb（字段全集含 type 专属位，读侧整体解析不经列拆解）。
--   * id = TSP ID_RE（^[a-z0-9_]{1,40}$，客户端提供或服务端 uuid hex 兜底），
--     主键 (user_id, id)——同 id 跨用户互不冲突（TSP 每用户独立目录的同构投影）；
--   * enabled 独立成列：引擎（票05）按「用户启用规则集」扫描时不解析 jsonb；
--   * created_at 建后不变（TSP 编辑保留原 created_at 的同语义——列表按其倒序），
--     upsert 仅更新 rule/enabled/updated_at。
CREATE TABLE monitor_rules (
    id         VARCHAR(40)  NOT NULL,
    user_id    BIGINT       NOT NULL,
    rule       JSONB        NOT NULL,
    enabled    BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_monitor_rules PRIMARY KEY (user_id, id)
);

-- 规则列表读路径（created_at 倒序 = TSP sort by created_at reverse）
CREATE INDEX idx_monitor_rules_user_created ON monitor_rules (user_id, created_at DESC, id DESC);
