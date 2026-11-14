package com.cosine.stock.infrastructure.storage.notify;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 事件路由存储（notification_routes，票17）：channel_ids 为 BIGINT[]，
 * 经 PG JDBC createArrayOf 写入（JdbcTemplate，无实体映射 —— 与 LlmUsageLogStore 同款
 * 纯 JdbcTemplate store）。UNIQUE(user_id, event_type) → upsert 语义。
 */
@Repository
public class NotificationRouteStore {

    private final JdbcTemplate jdbc;

    public NotificationRouteStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 路由记录（channelIds 为 BIGINT[] 的内存形态）。 */
    public record NotifyRoute(long userId, String eventType, long[] channelIds, int throttleSec,
                              LocalTime quietStart, LocalTime quietEnd, boolean enabled,
                              Instant updatedAt) {
    }

    /** 插入或覆盖（UNIQUE(user_id, event_type)）。 */
    public void upsert(NotifyRoute route) {
        jdbc.update("""
                INSERT INTO notification_routes
                    (user_id, event_type, channel_ids, throttle_sec, quiet_start, quiet_end, enabled, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (user_id, event_type) DO UPDATE SET
                    channel_ids = EXCLUDED.channel_ids,
                    throttle_sec = EXCLUDED.throttle_sec,
                    quiet_start = EXCLUDED.quiet_start,
                    quiet_end = EXCLUDED.quiet_end,
                    enabled = EXCLUDED.enabled,
                    updated_at = EXCLUDED.updated_at
                """, (ps) -> bind(ps, route));
    }

    public Optional<NotifyRoute> find(long userId, String eventType) {
        List<NotifyRoute> hits = jdbc.query("""
                SELECT user_id, event_type, channel_ids, throttle_sec, quiet_start, quiet_end, enabled, updated_at
                FROM notification_routes WHERE user_id = ? AND event_type = ?
                """, (rs, i) -> map(rs), userId, eventType);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    public List<NotifyRoute> listByUser(long userId) {
        return jdbc.query("""
                SELECT user_id, event_type, channel_ids, throttle_sec, quiet_start, quiet_end, enabled, updated_at
                FROM notification_routes WHERE user_id = ? ORDER BY event_type
                """, (rs, i) -> map(rs), userId);
    }

    /** 某事件类型的全部启用路由（SYSTEM 级桥接扇出：每个用户一条，票17 AC6）。 */
    public List<NotifyRoute> listEnabledByEventType(String eventType) {
        return jdbc.query("""
                SELECT user_id, event_type, channel_ids, throttle_sec, quiet_start, quiet_end, enabled, updated_at
                FROM notification_routes WHERE event_type = ? AND enabled = true
                """, (rs, i) -> map(rs), eventType);
    }

    private static void bind(PreparedStatement ps, NotifyRoute route) throws SQLException {
        ps.setLong(1, route.userId());
        ps.setString(2, route.eventType());
        Long[] channelIds = Arrays.stream(route.channelIds()).boxed().toArray(Long[]::new);
        ps.setArray(3, ps.getConnection().createArrayOf("bigint", channelIds));
        ps.setInt(4, route.throttleSec());
        if (route.quietStart() == null) {
            ps.setNull(5, Types.TIME);
            ps.setNull(6, Types.TIME);
        } else {
            ps.setObject(5, route.quietStart());
            ps.setObject(6, route.quietEnd());
        }
        ps.setBoolean(7, route.enabled());
        ps.setTimestamp(8, Timestamp.from(route.updatedAt() == null ? Instant.now() : route.updatedAt()));
    }

    private static NotifyRoute map(ResultSet rs) throws SQLException {
        Array ids = rs.getArray("channel_ids");
        Long[] channelIds = (Long[]) ids.getArray();
        LocalTime quietStart = rs.getObject("quiet_start", LocalTime.class);
        LocalTime quietEnd = rs.getObject("quiet_end", LocalTime.class);
        return new NotifyRoute(rs.getLong("user_id"), rs.getString("event_type"),
                Arrays.stream(channelIds).mapToLong(Long::longValue).toArray(),
                rs.getInt("throttle_sec"), quietStart, quietEnd,
                rs.getBoolean("enabled"), rs.getTimestamp("updated_at").toInstant());
    }
}
