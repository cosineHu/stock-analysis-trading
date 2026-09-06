package com.cosine.stock.domain.pipeline;

import com.cosine.stock.domain.market.PriceLimits;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 盘后数据质量校验纯域逻辑（票15）。三类指标：
 * <ul>
 *   <li>日K 缺失率：应到标的（轮询池 ∪ 上一分区出现过的标的）中当日未出现的占比；</li>
 *   <li>双源差异率：复权双源差异事件中超阈值事件的占比（复用票14 差异记录）；</li>
 *   <li>异常值计数：涨跌幅越界（板块涨跌停规则 + 1% 容差）或量为 0 价变的行数。</li>
 * </ul>
 * 阈值判定产出告警描述（超阈值 → SYSTEM 级事件，由应用层落 audit）。
 */
public final class DataQuality {

    /** 涨跌幅越界容差：板块涨跌停幅度 + 1%（数据源舍入/集合竞价边界容错）。 */
    public static final double ANOMALY_TOLERANCE = 0.01;

    private DataQuality() {
    }

    /** 单标的当日行情（前收/收/量），用于异常值判定。 */
    public record DailyMove(String symbol, double prevClose, double close, Double volume,
                            boolean riskWarning) {
    }

    /** 三项告警阈值（config 中心注入）。 */
    public record Thresholds(int maxMissingRateBps, int maxDualDiffRateBps, int maxAnomalyCount) {
    }

    /** 三类指标快照 + 明细。 */
    public record Metrics(int missingRateBps, int dualDiffRateBps, int anomalyCount,
                          int expectedSymbols, int presentSymbols,
                          int dualDiffExceeded, int dualDiffTotal,
                          List<String> missingSymbols, List<String> anomalies) {
    }

    /** 部分占比（基点）；总数为 0 时记 0（无预期标的 ≠ 满缺失）。 */
    public static int rateBps(long part, long total) {
        if (total <= 0 || part < 0) {
            return 0;
        }
        return (int) Math.round(part * 10000.0 / total);
    }

    /**
     * 异常值判定：|close-prev|/prev 超出板块涨跌幅（{@link PriceLimits}）
     * + 1% 容差，或量为 0（/缺失）但价格变动。前收 ≤0 或缺失不计（成分非法不造数）。
     */
    public static List<String> anomalies(List<DailyMove> moves, LocalDate tradeDate) {
        List<String> out = new ArrayList<>();
        for (DailyMove m : moves) {
            if (m.prevClose() <= 0) {
                continue;
            }
            double changePct = Math.abs(m.close() - m.prevClose()) / m.prevClose();
            double limitPct = PriceLimits.priceLimitPct(m.symbol(), tradeDate, m.riskWarning())
                    + ANOMALY_TOLERANCE;
            boolean priceOutOfRange = changePct > limitPct;
            boolean zeroVolumeMoved = (m.volume() == null || m.volume() == 0)
                    && m.close() != m.prevClose();
            if (priceOutOfRange) {
                out.add("%s: |change|=%.2f%% > limit %.0f%%+1%%".formatted(
                        m.symbol(), changePct * 100, PriceLimits.boardLimitPct(m.symbol()) * 100));
            } else if (zeroVolumeMoved) {
                out.add("%s: zero volume with price change %.2f%%".formatted(
                        m.symbol(), changePct * 100));
            }
        }
        return out;
    }

    /** 三类指标汇总。expected 为应到标的，present 为当日实际出现标的。 */
    public static Metrics evaluate(Set<String> expected, Set<String> present,
                                   List<DailyMove> moves, LocalDate tradeDate,
                                   int dualDiffExceeded, int dualDiffTotal) {
        Set<String> missing = new LinkedHashSet<>(expected);
        missing.removeAll(present);
        int presentExpected = 0;
        for (String s : expected) {
            if (present.contains(s)) {
                presentExpected++;
            }
        }
        List<String> anomalyList = anomalies(moves, tradeDate);
        return new Metrics(
                rateBps(missing.size(), expected.size()),
                rateBps(dualDiffExceeded, dualDiffTotal),
                anomalyList.size(),
                expected.size(), presentExpected,
                dualDiffExceeded, dualDiffTotal,
                List.copyOf(missing), anomalyList);
    }

    /** 阈值判定：返回越界告警描述（空 = 全部达标，不产生事件）。 */
    public static List<String> exceededThresholds(Metrics metrics, Thresholds thresholds) {
        List<String> alerts = new ArrayList<>();
        if (metrics.missingRateBps() > thresholds.maxMissingRateBps()) {
            alerts.add("missing-rate %dbps > %dbps (missing %d/%d)".formatted(
                    metrics.missingRateBps(), thresholds.maxMissingRateBps(),
                    metrics.missingSymbols().size(), metrics.expectedSymbols()));
        }
        if (metrics.dualDiffRateBps() > thresholds.maxDualDiffRateBps()) {
            alerts.add("dual-diff-rate %dbps > %dbps (exceeded %d/%d)".formatted(
                    metrics.dualDiffRateBps(), thresholds.maxDualDiffRateBps(),
                    metrics.dualDiffExceeded(), metrics.dualDiffTotal()));
        }
        if (metrics.anomalyCount() > thresholds.maxAnomalyCount()) {
            alerts.add("anomaly-count %d > %d".formatted(
                    metrics.anomalyCount(), thresholds.maxAnomalyCount()));
        }
        return alerts;
    }
}
