package com.cosine.stock.infrastructure.storage.monitor;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * lots 访问（票 M3-08，V15 单表；JdbcTemplate 纯 store——列式读写形与
 * MonitorRuleRepository 同款）。
 *
 * <p>语义：id = BIGSERIAL 服务端生成（TSP 客户端生成文件名 id 的服务端化；
 * POST 无 id 新建、带数字 id 更新——TSP lotSave upsert 同语义）；主键 (id) +
 * 全部读写谓词携带 user_id（跨用户 id 不可见，票03 教训）；列表序 = id ASC
 * （TSP load_all 文件名序）；写语义为 upsert：insert 生成 id、update 保留
 * created_at 仅更新业务列 + updated_at（TSP 编辑保留原值的同语义投影）。
 */
@Repository
public class LotRepository {

    private final JdbcTemplate jdbc;

    public LotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单条批次行（数量/价/百分比以 NUMERIC 承接，读取面 BigDecimal）。 */
    public record LotRow(long id, long userId, String symbol, BigDecimal qty, BigDecimal costPrice,
                         LocalDate buyDate, BigDecimal targetPct, BigDecimal stopPct,
                         LocalDate remindDate, int leadDays, Instant createdAt, Instant updatedAt) {
    }

    private static final String COLUMNS = """
            id, user_id, symbol, qty, cost_price, buy_date, target_pct, stop_pct,
            remind_date, lead_days, created_at, updated_at
            """;

    /** 本人全部批次（id 升序 = TSP load_all 文件名序）。 */
    public List<LotRow> lots(long userId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM lots WHERE user_id = ? ORDER BY id ASC",
                (rs, i) -> row(rs), userId);
    }

    /** 全用户批次（票 M3-08 引擎单轮虚拟规则装配入口；user_id 升序分组稳定）。 */
    public List<LotRow> lotsForAllUsers() {
        return jdbc.query("SELECT " + COLUMNS + " FROM lots ORDER BY user_id ASC, id ASC",
                (rs, i) -> row(rs));
    }

    /** 单条批次（用户隔离；无 → empty）。 */
    public Optional<LotRow> lot(long userId, long id) {
        List<LotRow> hits = jdbc.query("SELECT " + COLUMNS + " FROM lots WHERE user_id = ? AND id = ?",
                (rs, i) -> row(rs), userId, id);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 该用户批次总数（per-user 上限护栏的计数来源）。 */
    public long count(long userId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM lots WHERE user_id = ?", Long.class, userId);
        return count == null ? 0L : count;
    }

    /** 新建（BIGSERIAL 生成 id；created_at/updated_at 建行默认 now()）。 */
    public long insert(long userId, String symbol, BigDecimal qty, BigDecimal costPrice,
                       LocalDate buyDate, BigDecimal targetPct, BigDecimal stopPct,
                       LocalDate remindDate, int leadDays) {
        Long id = jdbc.queryForObject("""
                INSERT INTO lots (user_id, symbol, qty, cost_price, buy_date, target_pct,
                                  stop_pct, remind_date, lead_days)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, userId, symbol, qty, costPrice, buyDate, targetPct,
                stopPct, remindDate, leadDays);
        if (id == null) {
            throw new IllegalStateException("lots insert returned no id");
        }
        return id;
    }

    /** 更新（用户隔离谓词；created_at 保留建行值；返回更新行数，0 = 他人/不存在）。 */
    public int update(long userId, long id, String symbol, BigDecimal qty, BigDecimal costPrice,
                      LocalDate buyDate, BigDecimal targetPct, BigDecimal stopPct,
                      LocalDate remindDate, int leadDays) {
        return jdbc.update("""
                UPDATE lots SET symbol = ?, qty = ?, cost_price = ?, buy_date = ?, target_pct = ?,
                                stop_pct = ?, remind_date = ?, lead_days = ?, updated_at = now()
                WHERE user_id = ? AND id = ?
                """, symbol, qty, costPrice, buyDate, targetPct, stopPct, remindDate,
                leadDays, userId, id);
    }

    /** 删除单条（返回删除行数；跨用户/不存在 → 0，由 app 层归口 400）。 */
    public int delete(long userId, long id) {
        return jdbc.update("DELETE FROM lots WHERE user_id = ? AND id = ?", userId, id);
    }

    private static LotRow row(ResultSet rs) throws SQLException {
        return new LotRow(rs.getLong("id"), rs.getLong("user_id"), rs.getString("symbol"),
                rs.getBigDecimal("qty"), rs.getBigDecimal("cost_price"),
                rs.getObject("buy_date", LocalDate.class), rs.getBigDecimal("target_pct"),
                rs.getBigDecimal("stop_pct"), rs.getObject("remind_date", LocalDate.class),
                rs.getInt("lead_days"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
