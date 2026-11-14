package com.cosine.stock.infrastructure.storage.datasource;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 用户数据集路由偏好存储（user_dataset_routing，票18）：JdbcTemplate upsert
 * （UNIQUE(user_id, dataset)，与 NotificationRouteStore 同款纯 store）。
 * 仅服务用户级按需取数；票11 全局矩阵（domain ProviderRouting）不读本表。
 */
@Repository
public class UserDatasetRoutingStore {

    private final JdbcTemplate jdbc;

    public UserDatasetRoutingStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单条用户路由偏好。 */
    public record UserRoute(long userId, String dataset, String provider, int priority,
                            Instant updatedAt) {
    }

    /** 插入或覆盖（UNIQUE(user_id, dataset)）。 */
    public void upsert(UserRoute route) {
        jdbc.update("""
                INSERT INTO user_dataset_routing (user_id, dataset, provider, priority, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (user_id, dataset) DO UPDATE SET
                    provider = EXCLUDED.provider,
                    priority = EXCLUDED.priority,
                    updated_at = EXCLUDED.updated_at
                """, (ps) -> bind(ps, route));
    }

    public Optional<UserRoute> find(long userId, String dataset) {
        List<UserRoute> hits = jdbc.query("""
                SELECT user_id, dataset, provider, priority, updated_at
                FROM user_dataset_routing WHERE user_id = ? AND dataset = ?
                """, (rs, i) -> map(rs), userId, dataset);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    public List<UserRoute> listByUser(long userId) {
        return jdbc.query("""
                SELECT user_id, dataset, provider, priority, updated_at
                FROM user_dataset_routing WHERE user_id = ? ORDER BY dataset
                """, (rs, i) -> map(rs), userId);
    }

    public void delete(long userId, String dataset) {
        jdbc.update("DELETE FROM user_dataset_routing WHERE user_id = ? AND dataset = ?",
                userId, dataset);
    }

    private static void bind(PreparedStatement ps, UserRoute route) throws SQLException {
        ps.setLong(1, route.userId());
        ps.setString(2, route.dataset());
        ps.setString(3, route.provider());
        ps.setInt(4, route.priority());
        ps.setTimestamp(5, Timestamp.from(
                route.updatedAt() == null ? Instant.now() : route.updatedAt()));
    }

    private static UserRoute map(ResultSet rs) throws SQLException {
        return new UserRoute(rs.getLong("user_id"), rs.getString("dataset"),
                rs.getString("provider"), rs.getInt("priority"),
                rs.getTimestamp("updated_at").toInstant());
    }
}
