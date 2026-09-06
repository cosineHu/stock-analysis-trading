package com.cosine.stock.infrastructure.storage.pipeline;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * data_quality_snapshots 访问（票15）：盘后质量校验最新快照，按交易日一行
 * （trade_date 主键 upsert），进程重启后指标仍可查询。
 */
@Repository
public class DataQualitySnapshotStore {

    private final JdbcTemplate jdbc;

    public DataQualitySnapshotStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 单日质量快照（details 为 jsonb 字符串：缺失标的/异常明细/阈值）。 */
    public record QualitySnapshot(LocalDate tradeDate, int missingRateBps, int dualDiffRateBps,
                                  int anomalyCount, String details, Instant createdAt) {
    }

    public void upsert(QualitySnapshot snapshot) {
        jdbc.update("""
                INSERT INTO data_quality_snapshots
                    (trade_date, missing_rate_bps, dual_diff_rate_bps, anomaly_count, details, created_at)
                VALUES (?, ?, ?, ?, ?::jsonb, now())
                ON CONFLICT (trade_date) DO UPDATE SET
                    missing_rate_bps = EXCLUDED.missing_rate_bps,
                    dual_diff_rate_bps = EXCLUDED.dual_diff_rate_bps,
                    anomaly_count = EXCLUDED.anomaly_count,
                    details = EXCLUDED.details,
                    created_at = now()
                """, Date.valueOf(snapshot.tradeDate()), snapshot.missingRateBps(),
                snapshot.dualDiffRateBps(), snapshot.anomalyCount(), snapshot.details());
    }

    public Optional<QualitySnapshot> findLatest() {
        List<QualitySnapshot> rows = jdbc.query("""
                        SELECT trade_date, missing_rate_bps, dual_diff_rate_bps, anomaly_count, details, created_at
                        FROM data_quality_snapshots ORDER BY trade_date DESC LIMIT 1
                        """,
                (rs, i) -> new QualitySnapshot(rs.getDate(1).toLocalDate(), rs.getInt(2),
                        rs.getInt(3), rs.getInt(4), rs.getString(5), rs.getTimestamp(6).toInstant()));
        return rows.stream().findFirst();
    }
}
