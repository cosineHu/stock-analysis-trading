-- V32: 自选标记持仓（用户需求 2026-09-13「可以加入标记持仓，持仓分组固定在全部的右边」）
-- ——条目布尔标记而非真分组：持仓过滤走条目谓词（前端固定伪分组页签），
-- 不建 watchlist_groups 行、不进 group_ids，与分组 M:N 语义互不干扰。
ALTER TABLE watchlist_items ADD COLUMN position_flag BOOLEAN NOT NULL DEFAULT FALSE;
