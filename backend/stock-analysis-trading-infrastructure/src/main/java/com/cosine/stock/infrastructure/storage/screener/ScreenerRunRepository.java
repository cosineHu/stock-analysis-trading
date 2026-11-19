package com.cosine.stock.infrastructure.storage.screener;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * screener_runs 访问（票 M2-07，JdbcTemplate——「可见缓存日/当日全量」两种读形
 * 均为复合条件查询，不适配 Spring Data @Id 派生方法模型）。
 *
 * <p>jsonb 双向（ADR 惯例，见 PersistenceConfig / UserConfigValueRepository）：
 * 写侧连接串 stringtype=unspecified + 显式 {@code ?::jsonb}（JSON 文本解析为
 * jsonb，杜绝 to_jsonb(text) 的字符串标量双重编码）；读侧 {@code ::text} 取回
 * JSON 文本，不经 PGobject（无需注册读取 Converter）。
 *
 * <p>写语义为<b>追加插入</b>而非当日覆盖（V10 迁移注释）：today_ever 并集需要
 * 当日全部运行快照可回放，「当日最新一次」由查询侧排序保证；追加行数经
 * {@link #trimKeepingLatest} 按 (user, strategy, as_of) 保留最近 N 条封顶。
 */
@Repository
public class ScreenerRunRepository {

    /** 单 (user, strategy, as_of) 保留的快照条数上限（存储/LRU 放大防护，票07 评审）。 */
    public static final int RETENTION_PER_DAY = 20;

    private final JdbcTemplate jdbc;

    public ScreenerRunRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单条运行快照（snapshotJson/paramsJson 为 JSON 文本）。 */
    public record ScreenerRunRow(long id, long userId, String strategyKey, String paramsJson,
                                 LocalDate asOf, int rowCount, String snapshotJson,
                                 Instant createdAt) {
    }

    /** 追加一条运行快照，返回新行 id。 */
    public long insert(long userId, String strategyKey, String paramsJson,
                       LocalDate asOf, int rowCount, String snapshotJson) {
        Long id = jdbc.queryForObject("""
                INSERT INTO screener_runs
                    (user_id, strategy_key, params, as_of, row_count, result_snapshot, created_at)
                VALUES (?, ?, ?::jsonb, ?, ?, ?::jsonb, now())
                RETURNING id
                """, Long.class,
                userId, strategyKey, paramsJson, Date.valueOf(asOf), rowCount, snapshotJson);
        return id == null ? -1L : id;
    }

    /**
     * 追加后修剪：按 (user, strategy, as_of) 只保留最近 {@code keep} 条
     * （created_at 倒序），防当日刷 run 的存储/LRU 放大（票07 评审）。
     */
    public void trimKeepingLatest(long userId, String strategyKey, LocalDate asOf, int keep) {
        jdbc.update("""
                DELETE FROM screener_runs WHERE id IN (
                    SELECT id FROM screener_runs
                    WHERE user_id = ? AND strategy_key = ? AND as_of = ?
                    ORDER BY created_at DESC, id DESC
                    OFFSET ?
                )
                """, userId, strategyKey, Date.valueOf(asOf), keep);
    }

    /** 该用户在 as_of 当日的全部运行（created_at 升序——today_ever 并集按序合并，新行覆盖旧行）。 */
    public List<ScreenerRunRow> forDay(long userId, LocalDate asOf) {
        return jdbc.query("""
                SELECT id, user_id, strategy_key, params::text AS params, as_of,
                       row_count, result_snapshot::text AS snapshot, created_at
                FROM screener_runs
                WHERE user_id = ? AND as_of = ?
                ORDER BY created_at ASC, id ASC
                """, (rs, i) -> new ScreenerRunRow(
                        rs.getLong("id"), rs.getLong("user_id"), rs.getString("strategy_key"),
                        rs.getString("params"), rs.getDate("as_of").toLocalDate(),
                        rs.getInt("row_count"), rs.getString("snapshot"),
                        rs.getTimestamp("created_at").toInstant()),
                userId, Date.valueOf(asOf));
    }

    /** 全体用户在某数据日的运行（盘后管道全量结算；含 userId 供逐行归属）。 */
    public List<ScreenerRunRow> forDayAllUsers(LocalDate asOf) {
        return jdbc.query("""
                SELECT id, user_id, strategy_key, params::text AS params, as_of,
                       row_count, result_snapshot::text AS snapshot, created_at
                FROM screener_runs
                WHERE as_of = ?
                ORDER BY user_id ASC, created_at ASC, id ASC
                """, (rs, i) -> new ScreenerRunRow(
                        rs.getLong("id"), rs.getLong("user_id"), rs.getString("strategy_key"),
                        rs.getString("params"), rs.getDate("as_of").toLocalDate(),
                        rs.getInt("row_count"), rs.getString("snapshot"),
                        rs.getTimestamp("created_at").toInstant()),
                Date.valueOf(asOf));
    }

    /**
     * 可见缓存日 = 该用户全部运行的 <b>max(as_of)（交易日序）</b>——历史回跑
     * （对过去日补 run）不翻转缓存日（票07 评审；非「最近插入行的 as_of」）。
     * 从未运行 → 空。
     */
    public Optional<LocalDate> maxAsOfDay(long userId) {
        return jdbc.query("SELECT MAX(as_of) AS as_of FROM screener_runs WHERE user_id = ?",
                        (rs, i) -> rs.getDate("as_of"), userId).stream()
                .filter(Objects::nonNull)   // MAX 空集 → 单行 NULL
                .findFirst()
                .map(Date::toLocalDate);
    }

    /**
     * 该用户出现过的数据日（去重、倒序，封顶 {@code limit} 日）——M16-P3 回灌
     * 结算的扫描面：只回看有运行记录的日子，不做全表 distinct。
     */
    public List<LocalDate> recentAsOfDays(long userId, int limit) {
        return jdbc.query("""
                SELECT DISTINCT as_of FROM screener_runs
                 WHERE user_id = ?
                 ORDER BY as_of DESC
                 LIMIT ?
                """, (rs, i) -> rs.getDate("as_of").toLocalDate(), userId, limit);
    }

    /** 全体用户出现过的数据日（盘后管道全量结算面；与 {@link #recentAsOfDays} 同形）。 */
    public List<LocalDate> recentAsOfDaysAllUsers(int limit) {
        return jdbc.query("""
                SELECT DISTINCT as_of FROM screener_runs
                 ORDER BY as_of DESC
                 LIMIT ?
                """, (rs, i) -> rs.getDate("as_of").toLocalDate(), limit);
    }
}
