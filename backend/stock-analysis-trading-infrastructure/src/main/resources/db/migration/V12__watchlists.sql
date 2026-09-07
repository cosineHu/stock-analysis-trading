-- V12: 票 M3-01 watchlist 自选族——per-user 自选与分组持久化（api-contract §2.4，
-- D3 欠账收口）。三表：watchlists（每用户一张表，get-or-create）/
-- watchlist_items（自选条目）/ watchlist_groups（分组定义）。user_id 全覆盖。
-- 语义对齐 TSP app/services/watchlist.py（port-trace 同票登记）：
--   * 列表顺序 = items.sort ASC（TSP「新加在前、置顶=提到最前」的序数化投影）；
--   * UNIQUE(watchlist_id, symbol) 防重复加自选——重复添加=幂等合并分组而非新增行；
--   * group_ids BIGINT[] 多值成员关系（M:N：同一标的可属多组；空数组=未分组，
--     数组序 = 归入顺序，删组经 array_remove 摘标签保序）；
--   * 分组唯一名（user 内）+ 颜色枚举由应用层校验（TSP casefold 语义），DB 约束兜底。
CREATE TABLE watchlists (
    id         BIGSERIAL   PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_watchlists_user UNIQUE (user_id)
);

CREATE TABLE watchlist_items (
    id           BIGSERIAL   PRIMARY KEY,
    watchlist_id BIGINT      NOT NULL REFERENCES watchlists(id) ON DELETE CASCADE,
    user_id      BIGINT      NOT NULL,        -- 行级冗余：用户隔离谓词直接命中（同 notification_routes）
    symbol       VARCHAR(16) NOT NULL,        -- thscode canonical（ADR-0003：6 位代码 + 交易所后缀）
    note         TEXT        NOT NULL DEFAULT '',
    sort         INT         NOT NULL DEFAULT 0,      -- 越小越靠前（置顶/新加 = 取最小序号前移）
    group_ids    BIGINT[]    NOT NULL DEFAULT '{}',   -- 所属分组 id（空数组 = 未分组）
    added_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_watchlist_items_symbol UNIQUE (watchlist_id, symbol)
);

-- 自选列表读路径（watchlist 页全量有序读）
CREATE INDEX idx_watchlist_items_user_sort ON watchlist_items (user_id, sort, id);

CREATE TABLE watchlist_groups (
    id         BIGSERIAL   PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    name       VARCHAR(24) NOT NULL,
    color      VARCHAR(16) NOT NULL DEFAULT 'sky',  -- WatchlistGroupColor 枚举 code
    sort       INT         NOT NULL DEFAULT 0,      -- 分组栏顺序（reorder 按给定 id 序重排）
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_watchlist_groups_user_name UNIQUE (user_id, name)
);

-- 分组栏读路径（侧边栏/标签栏/分组视图共用）
CREATE INDEX idx_watchlist_groups_user_sort ON watchlist_groups (user_id, sort, id);
