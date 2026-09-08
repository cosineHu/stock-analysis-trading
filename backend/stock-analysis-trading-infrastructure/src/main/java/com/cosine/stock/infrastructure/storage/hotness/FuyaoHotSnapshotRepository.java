package com.cosine.stock.infrastructure.storage.hotness;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;

/**
 * fuyao 热榜快照累积表访问（票 M4-08，V19；JdbcTemplate 纯 store——
 * TrackRepository 同款）。本仓新增语义（TSP 无此物，port-trace 不登记）。
 *
 * <p>幂等语义（工单验收）：主键 (snapshot_date, board, symbol)——同日重拉走
 * {@link #upsertBatch} upsert <b>覆盖</b>（不重复累积，当日最新排名胜出；
 * 与 track_daily_runs「重跑覆盖当日点」同款，区别于 append 型时序）。
 *
 * <p>无 user_id：热榜排名属市场客观数据（全局共享累积，工单明示），列物化
 * 读路径同样全局。
 */
@Repository
public class FuyaoHotSnapshotRepository {

    /** 快照写入形（rank 必填——榜单行无排名不入库；heat 可空 = 未披露）。 */
    public record SnapshotInsert(String symbol, int rank, Double heat) {
    }

    /** 排名点读形（因子列物化：symbol × date → rank）。 */
    public record RankPoint(String symbol, LocalDate date, int rank) {
    }

    private final JdbcTemplate jdbc;

    public FuyaoHotSnapshotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 累积一批快照（幂等）：同 (snapshot_date, board, symbol) 重拉覆盖 rank/heat
     * 并刷新 updated_at，行数不增长。
     */
    @Transactional
    public void upsertBatch(LocalDate snapshotDate, String board, List<SnapshotInsert> rows) {
        for (SnapshotInsert row : rows) {
            jdbc.update("""
                    INSERT INTO fuyao_hot_snapshots (snapshot_date, board, symbol, rank, heat,
                                                     created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, now(), now())
                    ON CONFLICT (snapshot_date, board, symbol) DO UPDATE
                        SET rank = EXCLUDED.rank,
                            heat = COALESCE(EXCLUDED.heat, fuyao_hot_snapshots.heat),
                            updated_at = now()
                    """, Date.valueOf(snapshotDate), board, row.symbol(), row.rank(), row.heat());
        }
    }

    /**
     * 排名点序列（[from,to] 闭区间，date 升序、date 内 symbol 升序；null 端点 =
     * 不限——表本身受保留窗口约束，全量载入有界）。
     */
    public List<RankPoint> rankPoints(String board, LocalDate from, LocalDate to) {
        return jdbc.query("""
                SELECT symbol, snapshot_date, rank
                FROM fuyao_hot_snapshots
                WHERE board = ?
                  AND (?::date IS NULL OR snapshot_date >= ?::date)
                  AND (?::date IS NULL OR snapshot_date <= ?::date)
                ORDER BY snapshot_date ASC, symbol ASC
                """, (rs, i) -> new RankPoint(rs.getString("symbol"),
                rs.getDate("snapshot_date").toLocalDate(), rs.getInt("rank")),
                board, from == null ? null : Date.valueOf(from),
                from == null ? null : Date.valueOf(from),
                to == null ? null : Date.valueOf(to),
                to == null ? null : Date.valueOf(to));
    }

    /** 保留窗口：清理 snapshot_date 早于 cutoff 的行，返回删除行数（拉取后惰性调用）。 */
    public int deleteBefore(LocalDate cutoff) {
        return jdbc.update("DELETE FROM fuyao_hot_snapshots WHERE snapshot_date < ?",
                Date.valueOf(cutoff));
    }

    // ─────────────────────────────────────────────── 测试观测

    /** 行数（幂等测试断言面；board/date 可空 = 不限）。 */
    public long count(String board, LocalDate snapshotDate) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM fuyao_hot_snapshots
                WHERE (?::text IS NULL OR board = ?::text)
                  AND (?::date IS NULL OR snapshot_date = ?::date)
                """, Long.class,
                board, board,
                snapshotDate == null ? null : Date.valueOf(snapshotDate),
                snapshotDate == null ? null : Date.valueOf(snapshotDate));
        return count == null ? 0L : count;
    }
}
