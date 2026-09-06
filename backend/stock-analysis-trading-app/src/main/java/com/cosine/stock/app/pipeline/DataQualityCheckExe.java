package com.cosine.stock.app.pipeline;

import com.cosine.stock.app.adjustment.executor.AdjustmentDiscrepancyStore;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.pipeline.DataQuality;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.pipeline.DataQualitySnapshotStore;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 盘后数据质量校验（票15）：三类指标计算 + 阈值判定 + 快照落库 + 超阈值事件。
 *
 * <p>口径：
 * <ul>
 *   <li>日K缺失率：应到标的 = 轮询池 ∪ 上一分区（最近第二个 date= 分区）出现过的标的；
 *       当日分区（最新分区）缺失的占比（基点）；</li>
 *   <li>双源差异率：复用票14 AdjustmentDiscrepancyStore 近期批次，
 *       超阈值差异事件 / 全部差异事件（基点）；</li>
 *   <li>异常值：最新分区每标的 vs 上一分区收盘，
 *       {@link DataQuality#anomalies}（板块涨跌停 + 1% 容差 / 量为0价变）。</li>
 * </ul>
 *
 * <p>阈值经配置中心（SYSTEM 层 userId=0）每次运行即时解析；
 * 超阈值 → audit_logs QUALITY_ALERT（user_id NULL = SYSTEM 级事件，M3 通知路由消费）
 * + log.warn。快照按交易日 upsert（进程重启后可查）。
 */
@Component
public class DataQualityCheckExe {

    static final String MAX_MISSING_RATE_KEY = "market.quality.max-missing-rate-bps";
    static final String MAX_DUAL_DIFF_RATE_KEY = "market.quality.max-dual-diff-rate-bps";
    static final String MAX_ANOMALY_COUNT_KEY = "market.quality.max-anomaly-count";
    static final String ALERT_ACTION = "QUALITY_ALERT";

    private static final Logger log = LoggerFactory.getLogger(DataQualityCheckExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ParquetKlineRepository klineRepository;
    private final AdjustmentDiscrepancyStore discrepancyStore;
    private final SettingResolveQryExe settings;
    private final AuditLogRepository auditLogs;
    private final DataQualitySnapshotStore snapshotStore;
    private final RealtimeProperties properties;
    private final Clock clock;

    public DataQualityCheckExe(ParquetKlineRepository klineRepository,
                               AdjustmentDiscrepancyStore discrepancyStore,
                               SettingResolveQryExe settings,
                               AuditLogRepository auditLogs,
                               DataQualitySnapshotStore snapshotStore,
                               RealtimeProperties properties, Clock clock) {
        this.klineRepository = klineRepository;
        this.discrepancyStore = discrepancyStore;
        this.settings = settings;
        this.auditLogs = auditLogs;
        this.snapshotStore = snapshotStore;
        this.properties = properties;
        this.clock = clock;
    }

    /** 计算并落库当日质量快照；返回指标（含明细）。trade_date 取北京时区（与 job 行对齐）。 */
    public DataQuality.Metrics check() {
        LocalDate tradeDate = LocalDate.now(clock.withZone(MarketSessions.CN_TZ));
        LocalDate latest = klineRepository.latestPartitionDate();
        List<LocalDate> partitions = klineRepository.partitionDatesDesc();

        Set<String> expected = new LinkedHashSet<>(properties.getPoll().getSymbols());
        Map<String, KlineRow> prevRows = new LinkedHashMap<>();
        if (partitions.size() > 1) {
            for (KlineRow row : klineRepository.readPartitionAll(partitions.get(1))) {
                prevRows.put(row.symbol(), row);
                expected.add(row.symbol());   // 昨日出现过的标的今日应到
            }
        }
        Set<String> present = new LinkedHashSet<>();
        List<DataQuality.DailyMove> moves = new ArrayList<>();
        if (latest != null) {
            for (KlineRow row : klineRepository.readPartitionAll(latest)) {
                present.add(row.symbol());
                KlineRow prev = prevRows.get(row.symbol());
                if (prev != null) {
                    moves.add(new DataQuality.DailyMove(row.symbol(), prev.close(), row.close(),
                            row.volume(), false));
                }
            }
        }
        LocalDate anomalyDate = latest == null ? tradeDate : latest;

        List<AdjustmentDiscrepancyStore.Entry> recent = discrepancyStore.recent();
        int dualDiffExceeded = (int) recent.stream()
                .filter(e -> e.discrepancy().exceeds()).count();
        int dualDiffTotal = recent.size();

        DataQuality.Metrics metrics = DataQuality.evaluate(expected, present, moves,
                anomalyDate, dualDiffExceeded, dualDiffTotal);

        DataQuality.Thresholds thresholds = resolveThresholds();
        List<String> alerts = DataQuality.exceededThresholds(metrics, thresholds);
        for (String alert : alerts) {
            auditLogs.save(new AuditLog(null, ALERT_ACTION, alertDetail(alert, metrics)));
            log.warn("data quality alert: {}", alert);
        }

        snapshotStore.upsert(new DataQualitySnapshotStore.QualitySnapshot(
                tradeDate, metrics.missingRateBps(), metrics.dualDiffRateBps(),
                metrics.anomalyCount(), detailsJson(metrics, thresholds), null));
        log.info("data quality check: missingRate={}bps dualDiffRate={}bps anomalies={} alerts={}",
                metrics.missingRateBps(), metrics.dualDiffRateBps(), metrics.anomalyCount(),
                alerts.size());
        return metrics;
    }

    /** 阈值经配置链即时解析（SYSTEM 层；无缓存，改动下一次校验生效）。 */
    DataQuality.Thresholds resolveThresholds() {
        return new DataQuality.Thresholds(
                resolveInt(MAX_MISSING_RATE_KEY),
                resolveInt(MAX_DUAL_DIFF_RATE_KEY),
                resolveInt(MAX_ANOMALY_COUNT_KEY));
    }

    private int resolveInt(String key) {
        // 非密钥配置：SYSTEM 层(0) 与注册表默认已覆盖取值链
        return Integer.parseInt(settings.resolve(
                UserConfigValueRepository.SYSTEM_USER_ID, key).value().trim());
    }

    private static String detailsJson(DataQuality.Metrics metrics, DataQuality.Thresholds thresholds) {
        try {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("missing_symbols", metrics.missingSymbols());
            detail.put("anomalies", metrics.anomalies());
            detail.put("dual_diff_exceeded", metrics.dualDiffExceeded());
            detail.put("dual_diff_total", metrics.dualDiffTotal());
            detail.put("thresholds", Map.of(
                    "max_missing_rate_bps", thresholds.maxMissingRateBps(),
                    "max_dual_diff_rate_bps", thresholds.maxDualDiffRateBps(),
                    "max_anomaly_count", thresholds.maxAnomalyCount()));
            return JSON.writeValueAsString(detail);
        } catch (Exception e) {
            return "{\"error\":\"details serialization failed\"}";
        }
    }

    private static String alertDetail(String alert, DataQuality.Metrics metrics) {        try {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("alert", alert);
            detail.put("missing_rate_bps", metrics.missingRateBps());
            detail.put("dual_diff_rate_bps", metrics.dualDiffRateBps());
            detail.put("anomaly_count", metrics.anomalyCount());
            detail.put("missing_symbols", metrics.missingSymbols());
            detail.put("anomalies", metrics.anomalies());
            return JSON.writeValueAsString(detail);
        } catch (Exception e) {
            return "{\"alert\":\"" + alert + "\"}";
        }
    }
}
