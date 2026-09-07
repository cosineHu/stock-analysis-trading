-- V14: 票 M3-04 告警触发记录持久化（api-contract §2.7 AlertEvent）。语义镜像
-- TSP app/services/alert_store.py（port-trace 同票登记）：TSP 以
-- data/user_data/alerts.jsonl 一行一 JSON 追加 + 滚动清理 → 本侧上收为 PG 单表。
--   * ts = 毫秒 epoch（契约 AlertEvent.ts: number；TSP jsonl 行的 ts 同口径），
--     即记录的业务主键（TSP delete_one 以 ts 定位；无 DB 自增语义泄漏到契约）；
--   * id = BIGSERIAL 代理主键（仅存储层排序/去重用，不出契约）；
--   * user_id / rule_id / source / type 升列：user_id 为隔离谓词（票03 审查
--     教训——全部按 id/ts 的写 SQL 携带 AND user_id = ?），(user_id, ts) 复合
--     索引同时服务「时间倒序查询」与「保留窗口惰性清理」；source/type 支持
--     GET /api/alerts 过滤参数；payload 列承载 AlertEvent 完整形状 jsonb
--     （契约键全集含 ext 富化键，缺源 null 保留，读侧整体解析不经列拆解）；
--   * 保留窗口：TSP prune（近 7 天 + 上限 5000 条取交集）→ 本侧简化为
--     「app.monitor.alert-retention-days（默认 30）天数的写时惰性清理」
--     （插入后顺手删同用户超期行，不建定时任务——工单明示二选一）。
CREATE TABLE alerts (
    id      BIGSERIAL    NOT NULL,
    ts      BIGINT       NOT NULL,      -- 毫秒 epoch（契约 number）
    user_id BIGINT       NOT NULL,
    rule_id VARCHAR(40),                -- TSP ID_RE 形态或 null（系统级/演示批次）
    source  VARCHAR(32)  NOT NULL,      -- strategy / ladder / price / signal / market / ...
    type    VARCHAR(64)  NOT NULL,      -- 事件类型（炸板预警 / new_entry / ...）
    payload JSONB        NOT NULL,      -- AlertEvent 完整形状（契约键全集）
    CONSTRAINT pk_alerts PRIMARY KEY (id)
);

-- 读路径（时间倒序 + 过滤）与写时惰性清理共用
CREATE INDEX idx_alerts_user_ts ON alerts (user_id, ts DESC);
