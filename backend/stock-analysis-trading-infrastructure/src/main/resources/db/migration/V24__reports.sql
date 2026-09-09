-- V24: 票 M5-03 AI 日报产物面（spec Q4：PG reports 表 + Thymeleaf 渲染 + 报告 API
-- + TSP extensions 插槽自研页）。写入端 = 票04 调度编排链（AnalysisOrchestrateExe
-- 产物经 ReportRenderExe 渲染后 app 层直接落库），本表面只承载存储与只读 API——
-- 列表（trade_date DESC 分页）/ 详情（content_html + provenance）。
--
--   reports：
--     * id = 服务端生成 id（32 位 hex 形态，MiningRunExe run_id 同款），PK 即定位面；
--     * period ∈ morning/midday/close 三档（盘前/午盘/盘后，AnalysisReport 三时段
--       的存储编码），CHECK fail-closed；UNIQUE(period, trade_date)——同日同时段
--       一份日报（重跑覆盖归票04 编排语义，本表不提供 upsert）；
--     * content_html = Thymeleaf 渲染结果 HTML 正文（自家模板输出，非不受信输入）；
--       API 返回按 text/html 由前端 sandbox 受控渲染（extensions 页 iframe sandbox）；
--     * provenance = 披露五元组 jsonb（§10.7 强制：data_coverage/confidence/
--       generated_at/model/risk_notice），fail-closed 五字段缺一不静默补零——渲染
--       占位「（缺失）」并标「披露不完整」；写 ?::jsonb 读 ::text（V20 同款，
--       stringtype=unspecified 连接串）；
--     * title 可空（渲染标题可由 period/trade_date 派生，title 为列表显示增强）；
--     * 系统级产物（非 per-user）：全登录用户可读（V20 用户隔离先例不适用——日报
--       为全工作台共享视图，spec Q4「报告页」无用户维度）。
CREATE TABLE reports (
    id           VARCHAR(32)  NOT NULL,
    period       VARCHAR(16)  NOT NULL,
    trade_date   DATE         NOT NULL,
    title        VARCHAR(200),
    content_html TEXT         NOT NULL,
    provenance   JSONB        NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_reports PRIMARY KEY (id),
    CONSTRAINT ck_reports_period CHECK (period IN ('morning', 'midday', 'close')),
    CONSTRAINT uq_reports_period_trade_date UNIQUE (period, trade_date)
);

-- 列表读路径（分页 trade_date DESC）
CREATE INDEX idx_reports_trade_date ON reports (trade_date DESC);
