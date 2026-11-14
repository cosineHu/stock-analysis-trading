package com.cosine.stock.infrastructure.storage.track;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * track 三表访问（票 M4-09，V16；JdbcTemplate 纯 store——MonitorRuleRepository
 * 同款：完整 jsonb + 显式 {@code ?::jsonb} 写 / {@code ::text} 读，stringtype=
 * unspecified 连接串）。本仓新增语义（TSP 无此物，port-trace 不登记）。
 *
 * <p>幂等语义（工单验收）：track_daily_runs 主键 (registration_id, trade_date)
 * ——同交易日重跑走 {@link #saveDailyRun} upsert <b>覆盖当日点</b>（数据修复重跑
 * 语义），signals 同事务 delete+insert 替换（不重复记账）。
 *
 * <p>用户隔离：全部用户面读写谓词携带 user_id（票03 审查教训）；引擎面
 * （activeForAllUsers / 逐日写）按注册 id 定位、无用户维度。
 */
@Repository
public class TrackRepository {

    private final JdbcTemplate jdbc;

    public TrackRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 注册行（paramsJson 为参数快照完整 JSON 文本）。 */
    public record TrackRegistrationRow(long id, long userId, String strategyRef,
                                       String paramsJson, String status,
                                       Instant createdAt, Instant updatedAt) {
    }

    /** 逐日记账行（equityJson/positionsJson 为当日曲线点/持仓 jsonb 文本）。 */
    public record DailyRunRow(long registrationId, LocalDate tradeDate, String equityJson,
                              String positionsJson) {
    }

    /** 信号流水行（detailJson 为成交腿明细 jsonb 文本）。 */
    public record SignalRow(long id, long registrationId, LocalDate tradeDate, String symbol,
                            String direction, String detailJson) {
    }

    /** 信号写入形（无 id/created_at）。 */
    public record SignalInsert(String symbol, String direction, String detailJson) {
    }

    // ─────────────────────────────────────────────── 注册 CRUD

    /** 新建注册（status=ACTIVE），返回服务端生成 id。 */
    public long insert(long userId, String strategyRef, String paramsJson) {
        Long id = jdbc.queryForObject("""
                INSERT INTO track_registrations (user_id, strategy_ref, params, status,
                                                 created_at, updated_at)
                VALUES (?, ?, ?::jsonb, 'ACTIVE', now(), now())
                RETURNING id
                """, Long.class, userId, strategyRef, paramsJson);
        return id == null ? 0L : id;
    }

    /** 该用户全部注册（id 升序 = 创建序）。 */
    public List<TrackRegistrationRow> list(long userId) {
        return jdbc.query("""
                SELECT id, user_id, strategy_ref, params::text AS params, status,
                       created_at, updated_at
                FROM track_registrations
                WHERE user_id = ?
                ORDER BY id ASC
                """, (rs, i) -> registrationRow(rs), userId);
    }

    /** 该用户注册计数（per-user 上限护栏；COUNT 不载入 jsonb 载荷）。 */
    public long count(long userId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM track_registrations WHERE user_id = ?",
                Long.class, userId);
        return count == null ? 0L : count;
    }

    /** 单条注册（用户隔离；跨用户/不存在 → empty）。 */
    public Optional<TrackRegistrationRow> find(long userId, long id) {
        List<TrackRegistrationRow> hits = jdbc.query("""
                SELECT id, user_id, strategy_ref, params::text AS params, status,
                       created_at, updated_at
                FROM track_registrations
                WHERE user_id = ? AND id = ?
                """, (rs, i) -> registrationRow(rs), userId, id);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 引擎面：单条注册（按 id，无用户维度——回调逐注册处理）。 */
    public Optional<TrackRegistrationRow> findById(long id) {
        List<TrackRegistrationRow> hits = jdbc.query("""
                SELECT id, user_id, strategy_ref, params::text AS params, status,
                       created_at, updated_at
                FROM track_registrations
                WHERE id = ?
                """, (rs, i) -> registrationRow(rs), id);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 全部 ACTIVE 注册（引擎回调扫描面；id 升序保证逐注册处理序稳定）。 */
    public List<TrackRegistrationRow> activeForAllUsers() {
        return jdbc.query("""
                SELECT id, user_id, strategy_ref, params::text AS params, status,
                       created_at, updated_at
                FROM track_registrations
                WHERE status = 'ACTIVE'
                ORDER BY id ASC
                """, (rs, i) -> registrationRow(rs));
    }

    /** 启停（ACTIVE ↔ PAUSED）；返回更新行数（跨用户/不存在 → 0）。 */
    public int updateStatus(long userId, long id, String status) {
        return jdbc.update("""
                UPDATE track_registrations
                SET status = ?, updated_at = now()
                WHERE user_id = ? AND id = ?
                """, status, userId, id);
    }

    /**
     * 注销（级联删除注册 + 记账 + 信号，「不再关心的策略不占资源」；同事务保证
     * 三表无残行）。返回注册删除行数（跨用户/不存在 → 0，app 层归口 400）。
     */
    @Transactional
    public int delete(long userId, long id) {
        int removed = jdbc.update(
                "DELETE FROM track_registrations WHERE user_id = ? AND id = ?", userId, id);
        if (removed > 0) {
            jdbc.update("DELETE FROM track_daily_runs WHERE registration_id = ?", id);
            jdbc.update("DELETE FROM track_signals WHERE registration_id = ?", id);
        }
        return removed;
    }

    // ─────────────────────────────────────────────── 逐日记账

    /**
     * 落当日点（幂等/覆盖语义）：daily_runs upsert 覆盖 (registration_id,
     * trade_date)；signals 同事务先清当日再插入（同日重跑不重复记账）。
     */
    @Transactional
    public void saveDailyRun(long registrationId, LocalDate tradeDate, String equityJson,
                             String positionsJson, List<SignalInsert> signals) {
        jdbc.update("""
                INSERT INTO track_daily_runs (registration_id, trade_date, equity, positions,
                                              created_at, updated_at)
                VALUES (?, ?, ?::jsonb, ?::jsonb, now(), now())
                ON CONFLICT (registration_id, trade_date) DO UPDATE
                    SET equity = EXCLUDED.equity, positions = EXCLUDED.positions,
                        updated_at = now()
                """, registrationId, Date.valueOf(tradeDate), equityJson, positionsJson);
        jdbc.update("DELETE FROM track_signals WHERE registration_id = ? AND trade_date = ?",
                registrationId, Date.valueOf(tradeDate));
        for (SignalInsert signal : signals) {
            jdbc.update("""
                    INSERT INTO track_signals (registration_id, trade_date, symbol, direction,
                                               detail, created_at)
                    VALUES (?, ?, ?, ?, ?::jsonb, now())
                    """, registrationId, Date.valueOf(tradeDate), signal.symbol(),
                    signal.direction(), signal.detailJson());
        }
    }

    /** 记账序列（[from,to] 闭区间升序；null 端点 = 不限）。 */
    public List<DailyRunRow> runs(long registrationId, LocalDate from, LocalDate to) {
        return jdbc.query("""
                SELECT registration_id, trade_date, equity::text AS equity,
                       positions::text AS positions
                FROM track_daily_runs
                WHERE registration_id = ?
                  AND (?::date IS NULL OR trade_date >= ?::date)
                  AND (?::date IS NULL OR trade_date <= ?::date)
                ORDER BY trade_date ASC
                """, (rs, i) -> new DailyRunRow(rs.getLong("registration_id"),
                rs.getDate("trade_date").toLocalDate(),
                rs.getString("equity"), rs.getString("positions")),
                registrationId, from == null ? null : Date.valueOf(from),
                from == null ? null : Date.valueOf(from),
                to == null ? null : Date.valueOf(to),
                to == null ? null : Date.valueOf(to));
    }

    /** 最新一日记账（观察页「当前持仓」来源；无 → empty）。 */
    public Optional<DailyRunRow> latestRun(long registrationId) {
        List<DailyRunRow> hits = jdbc.query("""
                SELECT registration_id, trade_date, equity::text AS equity,
                       positions::text AS positions
                FROM track_daily_runs
                WHERE registration_id = ?
                ORDER BY trade_date DESC
                LIMIT 1
                """, (rs, i) -> new DailyRunRow(rs.getLong("registration_id"),
                rs.getDate("trade_date").toLocalDate(),
                rs.getString("equity"), rs.getString("positions")), registrationId);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.get(0));
    }

    /** 信号流水（日期倒序 + limit 截断，观察页表；[from,to] 可选）。 */
    public List<SignalRow> signals(long registrationId, LocalDate from, LocalDate to, int limit) {
        return jdbc.query("""
                SELECT id, registration_id, trade_date, symbol, direction, detail::text AS detail
                FROM track_signals
                WHERE registration_id = ?
                  AND (?::date IS NULL OR trade_date >= ?::date)
                  AND (?::date IS NULL OR trade_date <= ?::date)
                ORDER BY trade_date DESC, id DESC
                LIMIT ?
                """, (rs, i) -> new SignalRow(rs.getLong("id"), rs.getLong("registration_id"),
                rs.getDate("trade_date").toLocalDate(), rs.getString("symbol"),
                rs.getString("direction"), rs.getString("detail")),
                registrationId, from == null ? null : Date.valueOf(from),
                from == null ? null : Date.valueOf(from),
                to == null ? null : Date.valueOf(to),
                to == null ? null : Date.valueOf(to), Math.max(1, limit));
    }

    // ─────────────────────────────────────────────── 保留窗口清理

    /** 清理 trade_date 早于 cutoff 的记账行，返回删除行数（回调每轮惰性调用）。 */
    public int deleteRunsBefore(LocalDate cutoff) {
        return jdbc.update("DELETE FROM track_daily_runs WHERE trade_date < ?",
                Date.valueOf(cutoff));
    }

    /** 清理 trade_date 早于 cutoff 的信号行，返回删除行数（同上）。 */
    public int deleteSignalsBefore(LocalDate cutoff) {
        return jdbc.update("DELETE FROM track_signals WHERE trade_date < ?",
                Date.valueOf(cutoff));
    }

    /**
     * 无条件出清（表面；管理/测试路径）：三表全清并返回删除行数合计。
     * 内存面不适用——本域无进程内跟踪状态（TrackPipelineListener javadoc 声明）。
     */
    @Transactional
    public long purgeAll() {
        long signals = jdbc.update("DELETE FROM track_signals");
        long runs = jdbc.update("DELETE FROM track_daily_runs");
        long registrations = jdbc.update("DELETE FROM track_registrations");
        return signals + runs + registrations;
    }

    // ─────────────────────────────────────────────── 测试观测

    /** 单注册记账行数（幂等测试断言面）。 */
    public long countRuns(long registrationId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM track_daily_runs WHERE registration_id = ?",
                Long.class, registrationId);
        return count == null ? 0L : count;
    }

    /** 单注册信号行数（同上）。 */
    public long countSignals(long registrationId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM track_signals WHERE registration_id = ?",
                Long.class, registrationId);
        return count == null ? 0L : count;
    }

    private static TrackRegistrationRow registrationRow(ResultSet rs)
            throws SQLException {
        return new TrackRegistrationRow(rs.getLong("id"), rs.getLong("user_id"),
                rs.getString("strategy_ref"), rs.getString("params"), rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
    }
}
