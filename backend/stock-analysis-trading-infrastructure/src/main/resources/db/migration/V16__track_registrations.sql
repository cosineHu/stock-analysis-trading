-- V16: 票 M4-09 注册跟踪持久化（§10.3 注册跟踪模式后端）。本票为本仓新增语义
-- （TSP 无此物，port-trace 不登记——见工单 Comments）：策略注册后挂盘后管道回调、
-- 每日增量模拟的长期跟踪形态，产物是净值/持仓/信号流水（CONTEXT.md「注册跟踪」
-- ——记账非告警，与 monitor_rules 告警面互补）。
--
--   track_registrations：注册（策略引用 + 参数快照 + 启停）。
--     * strategy_ref = 主 entry 策略 id（26 builtin 之一，fail-closed 校验存在性）；
--     * params = 参数快照 jsonb 全形状 {entry_strategies[], exit_strategies[],
--       params{strategyId→raw}, matcher{...}, symbols[], start_date}——写前经
--       StrategyRegistry/StrategyParams/MatcherConfig 校验（fail-closed，不冒充），
--       读侧整体解析不经列拆解（monitor_rules 同款）；
--     * status ∈ ACTIVE / PAUSED（引擎只扫 ACTIVE；注销 = DELETE 级联三表，
--       「不再关心的策略不占资源」语义，数据不留残行）；
--     * id = BIGSERIAL 服务端生成（观察页以 id 定位，非 TSP 客户端 id 形态）；
--       user_id 全覆盖，全部用户面读写谓词携带（票03 审查教训）。
--
--   track_daily_runs：逐日记账（幂等键 = (registration_id, trade_date)，工单
--   「管道重跑同日不重复记账、数据修复重跑覆盖当日点」→ upsert 覆盖语义）。
--     * equity = {value, cash, exposure, positions} 当日净值 jsonb（portfolio
--       曲线点原样）；positions = [{symbol, name, entry_date, entry_price,
--       shares, entry_value, hold_days}] 当日收盘未平仓持仓 jsonb；
--     * 净值口径为「连续持仓」口径（引擎 liquidateAtEnd=false，无末日强平费），
--       与一次性全区间回测 interior 点严格一致（票09 口径一致性对拍）。
--
--   track_signals：信号流水（当日真实成交腿：BUY=入场腿 / SELL=出场腿；end 强平
--   腿不记账——跟踪口径无强平）。同日重跑随 track_daily_runs 一并 delete+insert
--   替换（同事务，不重复）。
--
--   保留窗口：app.track.retention-days（默认 365）天数，盘后回调每轮惰性清理
--   （trade_date 超期行，alerts 写时惰性清理同款，不建定时任务）；无条件出清路径 =
--   TrackRepository.purgeAll()（管理/测试面；本票无进程内跟踪状态，内存面不适用，
--   声明见 TrackPipelineListener javadoc）。
CREATE TABLE track_registrations (
    id           BIGSERIAL    NOT NULL,
    user_id      BIGINT       NOT NULL,
    strategy_ref VARCHAR(64)  NOT NULL,
    params       JSONB        NOT NULL,
    status       VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_track_registrations PRIMARY KEY (id),
    CONSTRAINT ck_track_registrations_status CHECK (status IN ('ACTIVE', 'PAUSED'))
);

-- 用户列表读路径 + 引擎 ACTIVE 扫描面（回调每轮一查）
CREATE INDEX idx_track_registrations_user ON track_registrations (user_id, id);
CREATE INDEX idx_track_registrations_status ON track_registrations (status);

CREATE TABLE track_daily_runs (
    registration_id BIGINT       NOT NULL,
    trade_date      DATE         NOT NULL,
    equity          JSONB        NOT NULL,
    positions       JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_track_daily_runs PRIMARY KEY (registration_id, trade_date)
);

-- 保留窗口惰性清理的扫面（按 trade_date 全表删超期行）
CREATE INDEX idx_track_daily_runs_date ON track_daily_runs (trade_date);

CREATE TABLE track_signals (
    id              BIGSERIAL    NOT NULL,
    registration_id BIGINT       NOT NULL,
    trade_date      DATE         NOT NULL,
    symbol          VARCHAR(16)  NOT NULL,
    direction       VARCHAR(8)   NOT NULL,
    detail          JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pk_track_signals PRIMARY KEY (id),
    CONSTRAINT ck_track_signals_direction CHECK (direction IN ('BUY', 'SELL'))
);

-- 注册×日期流水读路径（观察页信号流水表，日期倒序）+ 同日替换同事务 delete 谓词
CREATE INDEX idx_track_signals_reg_date ON track_signals (registration_id, trade_date DESC, id DESC);
CREATE INDEX idx_track_signals_date ON track_signals (trade_date);
