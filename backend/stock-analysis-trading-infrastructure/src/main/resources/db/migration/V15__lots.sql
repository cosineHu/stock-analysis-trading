-- V15: 票 M3-08 lots 持仓提醒持久化（api-contract §2.7 Lot 形状）。语义
-- 镜像 TSP app/strategy/lots.py + app/api/lots.py（port-trace 同票登记）：
-- TSP 以 data/user_data/lots/lot_{id}.json 一对象一文件存储 → 本侧上收为 PG 单表。
--   * id = BIGSERIAL 服务端生成（TSP 客户端生成 lot_{hex}_{token} id 的服务端化：
--     POST 无 id 新建、带 id 更新；派生虚拟规则 id lot_{id}_p / lot_{id}_d 由引擎
--     每轮从本表现算（不落 monitor_rules 表，见 MonitorEngineExe 票08 注）；
--   * qty/cost_price/target_pct/stop_pct 用 NUMERIC（TSP float 契约 number；
--     整数股与碎股/ETF 份额同型承接，读取面 BigDecimal → number）；
--   * buy_date/remind_date 可空 DATE（无 remind_date 的 lot 不产生到期提醒）；
--   * created_at 建后不变（TSP 编辑保留原值的同语义——upsert 仅更新业务列 +
--     updated_at）；user_id 全覆盖，全部读写谓词携带 user_id（票03 教训）。
CREATE TABLE lots (
    id          BIGSERIAL     NOT NULL,
    user_id     BIGINT        NOT NULL,
    symbol      VARCHAR(16)   NOT NULL,
    qty         NUMERIC(18, 4) NOT NULL DEFAULT 0,
    cost_price  NUMERIC(18, 6) NOT NULL DEFAULT 0,
    buy_date    DATE,
    target_pct  NUMERIC(12, 6) NOT NULL DEFAULT 0,
    stop_pct    NUMERIC(12, 6) NOT NULL DEFAULT 0,
    remind_date DATE,
    lead_days   INTEGER       NOT NULL DEFAULT 1,
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT pk_lots PRIMARY KEY (id)
);

-- 列表读路径（本人 lots 按 id 升序 = TSP load_all 文件名序）+ 引擎全量扫描面
CREATE INDEX idx_lots_user_id ON lots (user_id, id);
