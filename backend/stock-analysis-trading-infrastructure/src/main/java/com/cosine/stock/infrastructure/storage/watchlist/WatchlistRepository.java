package com.cosine.stock.infrastructure.storage.watchlist;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * watchlist 自选存储（票 M3-01，V12 三表；JdbcTemplate 复合查询为主——
 * 「有序全量读 + 数组列投影」不适配 Spring Data @Id 派生方法模型，
 * 与 {@link com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore} 同款纯 store）。
 *
 * <p>语义（TSP app/services/watchlist.py 镜像，port-trace 同票登记）：
 * <ul>
 *   <li>每用户一张 watchlists 行（get-or-create，UNIQUE(user_id) 幂等）；</li>
 *   <li>条目序 = sort ASC, id ASC；分组栏序 = sort ASC, id ASC；</li>
 *   <li>group_ids 为 BIGINT[] 多值成员关系（空数组 = 未分组），写侧
 *       {@code createArrayOf("bigint", …)}（同 NotificationRouteStore）；</li>
 *   <li>删组/清组的「摘标签」= {@code array_remove}（保其余分组序）；</li>
 *   <li>sort 重排由应用层按最终排列逐行写回（自选/分组均为用户内小集合）。</li>
 * </ul>
 * 用户隔离：全部读写在 SQL 谓词层携带 user_id。
 */
@Repository
public class WatchlistRepository {

    private final JdbcTemplate jdbc;

    public WatchlistRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 自选条目（groupIds 为 BIGINT[] 的内存形态，数组序 = 归入顺序；positionFlag =
     * 标记持仓布尔位，V32——非分组语义，过滤由应用层条目谓词承担）。
     */
    public record ItemRow(long id, long userId, String symbol, String note, int sort,
                          List<Long> groupIds, Instant addedAt, boolean positionFlag) {
    }

    /** 分组定义。 */
    public record GroupRow(long id, long userId, String name, String color, int sort,
                           Instant createdAt) {
    }

    // -------------------------------------------------------- watchlists 表

    /** 每用户一张 watchlists 行的 id（get-or-create；UNIQUE(user_id) 并发幂等）。 */
    public long watchlistId(long userId) {
        jdbc.update("INSERT INTO watchlists (user_id) VALUES (?) ON CONFLICT (user_id) DO NOTHING",
                userId);
        Long id = jdbc.queryForObject(
                "SELECT id FROM watchlists WHERE user_id = ?", Long.class, userId);
        if (id == null) {
            throw new IllegalStateException("watchlist row missing after get-or-create: " + userId);
        }
        return id;
    }

    // --------------------------------------------------- watchlist_items 表

    /** 该用户全部自选条目（列表序 = sort ASC, id ASC）。 */
    public List<ItemRow> items(long userId) {
        return jdbc.query("""
                SELECT id, user_id, symbol, note, sort, group_ids, added_at, position_flag
                FROM watchlist_items
                WHERE user_id = ?
                ORDER BY sort ASC, id ASC
                """, (rs, i) -> item(rs), userId);
    }

    /** 单条自选（用户隔离；无 → empty）。 */
    public Optional<ItemRow> item(long userId, String symbol) {
        List<ItemRow> hits = jdbc.query("""
                SELECT id, user_id, symbol, note, sort, group_ids, added_at, position_flag
                FROM watchlist_items
                WHERE user_id = ? AND symbol = ?
                """, (rs, i) -> item(rs), userId, symbol);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 新增自选条目（added_at = now()）。 */
    public void insertItem(long watchlistId, long userId, String symbol, String note,
                           int sort, List<Long> groupIds) {
        jdbc.update("""
                INSERT INTO watchlist_items
                    (watchlist_id, user_id, symbol, note, sort, group_ids, added_at)
                VALUES (?, ?, ?, ?, ?, ?, now())
                """, (ps) -> {
            ps.setLong(1, watchlistId);
            ps.setLong(2, userId);
            ps.setString(3, symbol);
            ps.setString(4, note);
            ps.setInt(5, sort);
            ps.setArray(6, groupIdsArray(ps, groupIds));
        });
    }

    /** 重加覆盖（TSP 同语义：note 重写、added_at 刷新）。 */
    public void touchItem(long itemId, long userId, String note, int sort) {
        jdbc.update("""
                UPDATE watchlist_items SET note = ?, sort = ?, added_at = now()
                WHERE id = ? AND user_id = ?
                """, note, sort, itemId, userId);
    }

    public void updateItemSort(long itemId, long userId, int sort) {
        jdbc.update("UPDATE watchlist_items SET sort = ? WHERE id = ? AND user_id = ?",
                sort, itemId, userId);
    }

    /** 成员关系整体写回（归组/移组/摘标签后的数组投影）。 */
    public void updateItemGroupIds(long itemId, long userId, List<Long> groupIds) {
        jdbc.update("UPDATE watchlist_items SET group_ids = ? WHERE id = ? AND user_id = ?",
                (ps) -> {
                    ps.setArray(1, groupIdsArray(ps, groupIds));
                    ps.setLong(2, itemId);
                    ps.setLong(3, userId);
                });
    }

    /** 标记/取消持仓（V32 布尔位；非分组语义，标的须已存在由应用层校验）。 */
    public void updateItemPositionFlag(long itemId, long userId, boolean flag) {
        jdbc.update("UPDATE watchlist_items SET position_flag = ? WHERE id = ? AND user_id = ?",
                flag, itemId, userId);
    }

    /** 删除单条自选（返回删除行数；不存在的 symbol → 0，TSP 静默同语义）。 */
    public int deleteItem(long userId, String symbol) {
        return jdbc.update(
                "DELETE FROM watchlist_items WHERE user_id = ? AND symbol = ?", userId, symbol);
    }

    /** 清空自选（返回移除数量，TSP clear() 同语义）。 */
    public int deleteAllItems(long userId) {
        return jdbc.update("DELETE FROM watchlist_items WHERE user_id = ?", userId);
    }

    /** 从该用户全部条目的 group_ids 中摘掉指定分组（删组/清组共用；返回受影响行数）。 */
    public int stripGroupFromItems(long userId, long groupId) {
        return jdbc.update("""
                UPDATE watchlist_items SET group_ids = array_remove(group_ids, ?)
                WHERE user_id = ? AND ? = ANY(group_ids)
                """, groupId, userId, groupId);
    }

    // --------------------------------------------------- watchlist_groups 表

    /** 该用户全部分组（分组栏序 = sort ASC, id ASC）。 */
    public List<GroupRow> groups(long userId) {
        return jdbc.query("""
                SELECT id, user_id, name, color, sort, created_at
                FROM watchlist_groups
                WHERE user_id = ?
                ORDER BY sort ASC, id ASC
                """, (rs, i) -> new GroupRow(rs.getLong("id"), rs.getLong("user_id"),
                        rs.getString("name"), rs.getString("color"), rs.getInt("sort"),
                        rs.getTimestamp("created_at").toInstant()), userId);
    }

    /** 单个分组（用户隔离；无 → empty）。 */
    public Optional<GroupRow> group(long userId, long groupId) {
        List<GroupRow> hits = jdbc.query("""
                SELECT id, user_id, name, color, sort, created_at
                FROM watchlist_groups
                WHERE user_id = ? AND id = ?
                """, (rs, i) -> new GroupRow(rs.getLong("id"), rs.getLong("user_id"),
                        rs.getString("name"), rs.getString("color"), rs.getInt("sort"),
                        rs.getTimestamp("created_at").toInstant()), userId, groupId);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 新建分组（追加到分组栏末尾 = 现有最大 sort + 1）。 */
    public long insertGroup(long userId, String name, String color) {
        Integer nextSort = jdbc.queryForObject(
                "SELECT COALESCE(MAX(sort), -1) + 1 FROM watchlist_groups WHERE user_id = ?",
                Integer.class, userId);
        Long id = jdbc.queryForObject("""
                INSERT INTO watchlist_groups (user_id, name, color, sort)
                VALUES (?, ?, ?, ?)
                RETURNING id
                """, Long.class, userId, name, color, nextSort == null ? 0 : nextSort);
        if (id == null) {
            throw new IllegalStateException("watchlist group insert returned no id");
        }
        return id;
    }

    /** 改名/改色（color null = 保留现值，TSP rename 同语义）。 */
    public void updateGroup(long userId, long groupId, String name, String color) {
        jdbc.update("""
                UPDATE watchlist_groups
                SET name = ?, color = COALESCE(?, color), updated_at = now()
                WHERE user_id = ? AND id = ?
                """, name, color, userId, groupId);
    }

    /** 删除分组定义（返回删除行数；成员关系的摘标签由 stripGroupFromItems 承担）。 */
    public int deleteGroup(long userId, long groupId) {
        return jdbc.update("DELETE FROM watchlist_groups WHERE user_id = ? AND id = ?",
                userId, groupId);
    }

    public void updateGroupSort(long groupId, long userId, int sort) {
        jdbc.update("UPDATE watchlist_groups SET sort = ?, updated_at = now() "
                        + "WHERE id = ? AND user_id = ?",
                sort, groupId, userId);
    }

    // ------------------------------------------------------------- 辅助

    private static ItemRow item(ResultSet rs) throws SQLException {
        Array ids = rs.getArray("group_ids");
        Long[] groupIds = ids == null ? new Long[0] : (Long[]) ids.getArray();
        return new ItemRow(rs.getLong("id"), rs.getLong("user_id"), rs.getString("symbol"),
                rs.getString("note"), rs.getInt("sort"),
                Arrays.stream(groupIds).mapToLong(Long::longValue).boxed().toList(),
                rs.getTimestamp("added_at").toInstant(), rs.getBoolean("position_flag"));
    }

    private static Array groupIdsArray(PreparedStatement ps, List<Long> groupIds)
            throws SQLException {
        Long[] boxed = groupIds.toArray(Long[]::new);
        return ps.getConnection().createArrayOf("bigint", boxed);
    }
}
