package com.cosine.stock.infrastructure.storage.screener;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * strategy_pool_state 表访问（V36；JdbcTemplate 纯 store——CustomFactorRepository
 * 同款）。上游 TSP 为单用户 JSON 文件（services/strategy_pool.py 全量读写 +
 * revision），本仓 per-user 单行 jsonb 三段（groups/pool/meta），形状与上游
 * 文件结构一一对应；状态机与归一化在 app 层 Exe，本仓储只做读写。
 */
@Repository
public class StrategyPoolRepository {

    private final JdbcTemplate jdbc;

    public StrategyPoolRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 池状态行（三段为 jsonb 文本；无行 = 未初始化，调用方按空状态起步）。 */
    public record PoolStateRow(long userId, long revision, String groupsJson,
                               String poolJson, String metaJson) {
    }

    private static final String SELECT_COLUMNS = """
            SELECT user_id, revision, groups::text AS groups, pool::text AS pool,
                   meta::text AS meta
            FROM strategy_pool_state
            """;

    /** 单用户状态（不存在 → empty）。 */
    public Optional<PoolStateRow> find(long userId) {
        List<PoolStateRow> hits = jdbc.query(
                SELECT_COLUMNS + " WHERE user_id = ?", StrategyPoolRepository::row, userId);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 整体替换写（revision 已由调用方 +1；UNIQUE (user_id) upsert）。 */
    public void save(long userId, long revision, String groupsJson,
                     String poolJson, String metaJson) {
        jdbc.update("""
                INSERT INTO strategy_pool_state (user_id, revision, groups, pool, meta, updated_at)
                VALUES (?, ?, ?::jsonb, ?::jsonb, ?::jsonb, now())
                ON CONFLICT (user_id) DO UPDATE SET
                    revision = EXCLUDED.revision,
                    groups = EXCLUDED.groups,
                    pool = EXCLUDED.pool,
                    meta = EXCLUDED.meta,
                    updated_at = now()
                """, userId, revision, groupsJson, poolJson, metaJson);
    }

    private static PoolStateRow row(ResultSet rs, int i) throws SQLException {
        return new PoolStateRow(rs.getLong("user_id"), rs.getLong("revision"),
                rs.getString("groups"), rs.getString("pool"), rs.getString("meta"));
    }
}
