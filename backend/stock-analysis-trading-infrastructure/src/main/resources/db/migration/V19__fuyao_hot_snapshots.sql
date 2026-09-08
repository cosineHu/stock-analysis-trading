-- V19: 票 M4-08 热度因子数据面——fuyao 热榜排名快照累积时序表。本票为本仓新增
-- 语义（TSP 无此物，port-trace 不登记；CONTEXT.md「热度因子」：per-user 按需拉取
-- + 本地累积，属用户数据面（非全局管道——不建周期任务，拉取触发者需有 fuyao key，
-- 无 key 不触发，spec 决议 Q8 SYSTEM key 池机制存在后再议）。
--
--   fuyao_hot_snapshots：拉取日/榜型/symbol/排名（市场客观数据，全局共享累积——
--   不同用户触发拉取汇入同一时序，排名因子族 heat_rank_level/heat_rank_change 的
--   依赖列 heat_rank 由此物化）。
--     * 主键 (snapshot_date, board, symbol)：幂等同日重拉不重复累积（upsert 覆盖，
--       当日最新值胜出；TrackRepository.saveDailyRun 幂等键同款语义）；
--     * board ∈ hot（热股榜）/ skyrocket（飙升榜）——两榜排名逻辑不同（契约
--       避错要点），不得互替；排名因子族消费 hot 榜，skyrocket 先累积供后续
--       因子扩展（本票不接线消费，如实声明）；
--     * heat 可空（null = 上游未披露，禁止补零——CONTEXT.md「降级点亮」）；
--     * 保留窗口：app.factor.hotness.retention-days（默认 365，上游排名走势
--       可查窗口为最近一年），拉取成功后惰性清理（alerts/track 写时惰性清理
--       同款，不建定时任务）。
--
--   无 user_id：热榜排名属市场客观数据（工单「PG、全局共享」），非用户资产；
--   拉取动作带 per-user key（user_secrets → env 兜底，MarketDumpImporter 链），
--   累积产物全局共享。
CREATE TABLE fuyao_hot_snapshots (
    snapshot_date DATE              NOT NULL,
    board         VARCHAR(16)       NOT NULL,
    symbol        VARCHAR(16)       NOT NULL,
    rank          INTEGER           NOT NULL,
    heat          DOUBLE PRECISION,
    created_at    TIMESTAMPTZ       NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ       NOT NULL DEFAULT now(),
    CONSTRAINT pk_fuyao_hot_snapshots PRIMARY KEY (snapshot_date, board, symbol),
    CONSTRAINT ck_fuyao_hot_snapshots_board CHECK (board IN ('hot', 'skyrocket'))
);

-- 因子列物化读路径（按日期窗装载）；同表兼作保留窗口清理谓词面
CREATE INDEX idx_fuyao_hot_snapshots_date ON fuyao_hot_snapshots (snapshot_date);
