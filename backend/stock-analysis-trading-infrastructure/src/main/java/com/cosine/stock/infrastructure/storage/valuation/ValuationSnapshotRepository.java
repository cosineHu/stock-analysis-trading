package com.cosine.stock.infrastructure.storage.valuation;

import com.cosine.stock.domain.market.ValuationSnapshot;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * valuation_snapshots 访问（票 M2-08，JdbcTemplate）。读形均为复合查询
 * （per-symbol 最新 / 历史序列 / 全局最新日），不适配 Spring Data 派生方法模型。
 * Double ↔ DOUBLE PRECISION 直映射，无 jsonb（无需 Converter 注册）。
 */
@Repository
public class ValuationSnapshotRepository {

    private final JdbcTemplate jdbc;

    public ValuationSnapshotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 读取视图：估值行 + 落库交易日。 */
    public record ValuationRow(ValuationSnapshot snapshot, LocalDate tradeDate) {
    }

    /** 批量落库（同 (thscode, trade_date) 覆盖更新——当日重拉以最新为准）。 */
    public void upsertBatch(List<ValuationSnapshot> snapshots, LocalDate tradeDate) {
        jdbc.batchUpdate("""
                INSERT INTO valuation_snapshots
                    (thscode, trade_date, pe_ttm, pe_mrq, pb_mrq, ps_ttm, pcf_ttm, fetched_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now())
                ON CONFLICT (thscode, trade_date) DO UPDATE SET
                    pe_ttm = EXCLUDED.pe_ttm,
                    pe_mrq = EXCLUDED.pe_mrq,
                    pb_mrq = EXCLUDED.pb_mrq,
                    ps_ttm = EXCLUDED.ps_ttm,
                    pcf_ttm = EXCLUDED.pcf_ttm,
                    fetched_at = now()
                """, snapshots, 100,
                (ps, s) -> {
                    ps.setString(1, s.symbol());
                    ps.setDate(2, Date.valueOf(tradeDate));
                    ps.setObject(3, s.peTtm());
                    ps.setObject(4, s.peMrq());
                    ps.setObject(5, s.pbMrq());
                    ps.setObject(6, s.psTtm());
                    ps.setObject(7, s.pcfTtm());
                });
    }

    /** 每标的最新一行（DISTINCT ON：局部刷新下各标的交易日可不同）。 */
    public Map<String, ValuationRow> latestPerSymbol() {
        return jdbc.query("""
                SELECT DISTINCT ON (thscode) thscode, trade_date,
                       pe_ttm, pe_mrq, pb_mrq, ps_ttm, pcf_ttm
                FROM valuation_snapshots
                ORDER BY thscode, trade_date DESC
                """, rs -> {
            Map<String, ValuationRow> out = new LinkedHashMap<>();
            // ResultSetExtractor 自行推进游标：首行前必须先 next()（before-start 读列直接抛 24000）
            while (rs.next()) {
                out.put(rs.getString("thscode"), new ValuationRow(snapshotOf(rs), rs.getDate("trade_date").toLocalDate()));
            }
            return out;
        });
    }

    /** 单标的观测序列（trade_date 升序，供分位计算；空序列 = 观测不足）。 */
    public List<Double> history(String thscode, String column, int limit) {
        if (!VALUATION_COLUMNS.contains(column)) {
            throw new IllegalArgumentException("unknown valuation column: " + column);
        }
        // 近 limit 条观测升序回放：先取最新 limit 条（DESC）再反转（升序语义固化，供分位/回放）
        List<Double> rows = jdbc.query("""
                SELECT %s FROM valuation_snapshots
                WHERE thscode = ? AND %s IS NOT NULL
                ORDER BY trade_date DESC LIMIT ?
                """.formatted(column, column),
                (rs, i) -> rs.getDouble(1), thscode, limit);
        Collections.reverse(rows);
        return rows;
    }

    /** 全表最新交易日（空表 → empty；陈旧度判定）。 */
    public Optional<LocalDate> latestDate() {
        return jdbc.query("SELECT MAX(trade_date) AS trade_date FROM valuation_snapshots",
                        (rs, i) -> rs.getDate("trade_date")).stream()
                .filter(Objects::nonNull)
                .findFirst()
                .map(Date::toLocalDate);
    }

    private static ValuationSnapshot snapshotOf(ResultSet rs) throws SQLException {
        return new ValuationSnapshot(
                rs.getString("thscode"),
                getNullableDouble(rs, "pe_ttm"),
                getNullableDouble(rs, "pe_mrq"),
                getNullableDouble(rs, "pb_mrq"),
                getNullableDouble(rs, "ps_ttm"),
                getNullableDouble(rs, "pcf_ttm"));
    }

    private static Double getNullableDouble(ResultSet rs, String column) throws SQLException {
        double v = rs.getDouble(column);
        return rs.wasNull() ? null : v;
    }

    /** 分位可计算列白名单（history 的动态列名只允许出自这里，杜绝拼接注入）。 */
    static final Set<String> VALUATION_COLUMNS =
            Set.of("pe_ttm", "pe_mrq", "pb_mrq", "ps_ttm", "pcf_ttm");
}
