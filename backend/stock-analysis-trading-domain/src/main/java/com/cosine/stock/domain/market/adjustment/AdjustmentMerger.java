package com.cosine.stock.domain.market.adjustment;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 复权双源合并（票14）：事件并集（key = symbol+exDate）+ 来源标记 + 因子校验。
 *
 * <ul>
 *   <li>两源同键 → 单事件，source=BOTH，成分取 fuyao（主基准，含配股公式口径），
 *       因子取 fuyao 推导值；两因子均存在时逐对比较；</li>
 *   <li>仅 fuyao → FUYAO；仅 TickFlow → TICKFLOW（成分不可得，仅原始因子）；</li>
 *   <li>差异 diffBps（fuyao 基准）&gt; thresholdBps → exceeded 告警；
 *       ≤ 阈值 → withinThreshold 静默记录（可查来源）。</li>
 * </ul>
 */
public final class AdjustmentMerger {

    /** 默认阈值 10 bps = 0.1%（config: market.adj-merge.threshold-bps 可配）。 */
    public static final int DEFAULT_THRESHOLD_BPS = 10;

    public record MergeResult(
            List<AdjustmentEvent> mergedEvents,
            List<AdjustmentDiscrepancy> exceeded,
            List<AdjustmentDiscrepancy> withinThreshold) {
    }

    private AdjustmentMerger() {
    }

    public static MergeResult merge(List<AdjustmentEvent> fuyaoEvents,
                                    List<AdjustmentEvent> tickflowEvents,
                                    int thresholdBps) {
        Map<String, AdjustmentEvent> fuyao = index(fuyaoEvents);
        Map<String, AdjustmentEvent> tickflow = index(tickflowEvents);

        List<AdjustmentEvent> merged = new ArrayList<>();
        List<AdjustmentDiscrepancy> exceeded = new ArrayList<>();
        List<AdjustmentDiscrepancy> within = new ArrayList<>();

        Map<String, AdjustmentEvent> union = new LinkedHashMap<>(fuyao);
        tickflow.forEach((k, v) -> union.putIfAbsent(k, v));

        for (Map.Entry<String, AdjustmentEvent> e : union.entrySet()) {
            AdjustmentEvent f = fuyao.get(e.getKey());
            AdjustmentEvent t = tickflow.get(e.getKey());
            if (f != null && t != null) {
                merged.add(f.withSource(AdjustmentSource.BOTH, f.exFactor()));
                if (f.exFactor() != null && t.exFactor() != null) {
                    double diffBps = diffBps(f.exFactor(), t.exFactor());
                    if (diffBps == 0) {
                        continue;   // 完全一致：无差异记录
                    }
                    boolean exceeds = diffBps > thresholdBps;
                    AdjustmentDiscrepancy d = new AdjustmentDiscrepancy(
                            f.symbol(), f.exDate(), f.exFactor(), t.exFactor(), diffBps, exceeds);
                    (exceeds ? exceeded : within).add(d);
                }
            } else if (f != null) {
                merged.add(f);
            } else {
                merged.add(t);
            }
        }
        merged.sort(Comparator.comparing(AdjustmentEvent::symbol)
                .thenComparing(AdjustmentEvent::exDate));
        return new MergeResult(List.copyOf(merged), List.copyOf(exceeded), List.copyOf(within));
    }

    /** fuyao 基准的差异（基点）：|f−t|/f × 10000。 */
    public static double diffBps(double fuyaoFactor, double tickflowFactor) {
        return Math.abs(fuyaoFactor - tickflowFactor) / fuyaoFactor * 10_000;
    }

    private static Map<String, AdjustmentEvent> index(List<AdjustmentEvent> events) {
        Map<String, AdjustmentEvent> index = new LinkedHashMap<>();
        for (AdjustmentEvent e : events) {
            index.putIfAbsent(key(e.symbol(), e.exDate()), e);
        }
        return index;
    }

    private static String key(String symbol, LocalDate exDate) {
        return symbol + "|" + exDate;
    }
}
