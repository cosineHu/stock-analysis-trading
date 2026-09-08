-- V18: 票 M4-06/M4-07 因子平台用户态持久化。上游 TSP 为 user_data JSON 文件
-- （app/factors/store.py / app/backtest/candidates.py），本仓入库 per-user
-- （spec Implementation Decisions：PG 用户态表，Flyway 迁移）。
--
--   custom_factors：自定义（custom）/复合（composite）因子定义。
--     * id = BIGSERIAL 服务端主键；factor_id = 用户面因子 id（uf_*/cf_* slug，
--       store.py CUSTOM_ID_PATTERN/COMPOSITE_ID_PATTERN 同款）——注册表运行期
--       id = 'u' || user_id || '_' || factor_id（多用户共享注册表防撞，票06
--       裁量声明，见 CustomFactorSpecs）；
--     * "group" = 展示分组（保留字加引号）；formula：custom = DSL 公式文本、
--       composite = 成员加权 zscore 和的渲染文本（展示面）；
--     * members = composite 成员权重表 jsonb {factor_id: weight}（custom 为
--       NULL）——TSP definition["members"] 对应物（渲染文本 %g 会丢精度，权重
--       以 jsonb 为权威）；direction ∈ high|low|none；status 生命周期
--       draft→active→watch→retired（合法迁移矩阵 fail-closed，FactorLifecycle）；
--     * version = 注册表版本门禁（重复 id 须提升，registry.register 同语义）；
--     * user_id 全覆盖，全部用户面读写谓词携带（票03 审查教训）。
--
--   research_candidates：研究候选轻量存取（票 M4-07，§2.8 candidates CRUD）。
--     * id = uuid hex 32（TSP uuid4().hex 同形态，客户端不指定）；
--     * config/metrics = 白名单过滤后的 jsonb（candidates.py _CONFIG_FIELDS/
--       _METRIC_FIELDS 同款白名单，写侧过滤）；promote/publish 升格动作归
--       M4.5（spec Further Notes 裁量）。
CREATE TABLE custom_factors (
    id          BIGSERIAL    NOT NULL,
    user_id     BIGINT       NOT NULL,
    kind        VARCHAR(16)  NOT NULL,
    factor_id   VARCHAR(64)  NOT NULL,
    label       VARCHAR(32)  NOT NULL,
    "group"     VARCHAR(24)  NOT NULL,
    formula     TEXT         NOT NULL,
    members     JSONB        NULL,
    description VARCHAR(500) NOT NULL DEFAULT '',
    direction   VARCHAR(8)   NOT NULL DEFAULT 'none',
    status      VARCHAR(16)  NOT NULL DEFAULT 'draft',
    version     INT          NOT NULL DEFAULT 1,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_custom_factors PRIMARY KEY (id),
    CONSTRAINT uq_custom_factors_user_factor UNIQUE (user_id, factor_id),
    CONSTRAINT ck_custom_factors_kind CHECK (kind IN ('custom', 'composite')),
    CONSTRAINT ck_custom_factors_direction CHECK (direction IN ('high', 'low', 'none')),
    CONSTRAINT ck_custom_factors_status CHECK (status IN ('draft', 'active', 'watch', 'retired'))
);

-- 用户目录列表读路径（id 升序 = 创建序）+ 启动装载全表扫面
CREATE INDEX idx_custom_factors_user ON custom_factors (user_id, id);

CREATE TABLE research_candidates (
    id         VARCHAR(32)  NOT NULL,
    user_id    BIGINT       NOT NULL,
    kind       VARCHAR(16)  NOT NULL,
    name       VARCHAR(80)  NOT NULL,
    source_id  VARCHAR(120) NOT NULL,
    config     JSONB        NOT NULL,
    metrics    JSONB        NOT NULL,
    data_as_of DATE         NULL,
    status     VARCHAR(16)  NOT NULL DEFAULT 'pending',
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_research_candidates PRIMARY KEY (id),
    CONSTRAINT ck_research_candidates_kind CHECK (kind IN ('factor', 'strategy')),
    CONSTRAINT ck_research_candidates_status CHECK (status IN ('pending', 'validated', 'rejected'))
);

-- 候选列表读路径（创建倒序 = TSP items.insert(0) 语义）
CREATE INDEX idx_research_candidates_user ON research_candidates (user_id, created_at DESC);
