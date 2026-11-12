package com.cosine.stock.app.guardian;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 守护判定核心（票03）：上游 {@code app/backtest/guardian.py} 逐函数移植 +
 * robust_score（robust_optimizer.py:62-80）。纯函数、无 IO；常量与三态门
 * 优先级逐条对齐源文件（javadoc 引用行号），语义偏离即移植 bug。
 *
 * <p>与挖掘的分工（上游模块 docstring 原文）：守护只在「发布/入护基线之后的
 * 新数据」上复验，结果绝不反馈进取参加权（逐层 OOS 纪律）。
 *
 * <p>objective 白名单（本部署收窄，spec 关键决定 3）：{@code sharpe /
 * annual_return / max_drawdown}——上游 PRIMARY_OBJECTIVES ∩ 本仓 SimStats
 * 实有键；{@code mc_maxdd_*}（Monte Carlo）/ {@code sortino / calmar /
 * profit_factor / total_return / avg_pnl / median_pnl} 本仓回测 stats 不产，
 * 采纳面具名拒绝；{@code win_rate} 上游列 DEGENERATE_OBJECTIVES
 * （guards.py:22-26，交易数少时可被运气推极端）禁止作主目标——即使本仓有
 * 该键也不收。
 */
public final class GuardianCheckPolicy {

    public static final String ALGORITHM_VERSION = "guardian-v1";
    public static final int MIN_NEW_TRADING_DAYS = 30;
    public static final int MIN_SEGMENT_DAYS = 14;
    public static final int K_SEGMENTS_MIN = 2;
    public static final int K_SEGMENTS_MAX = 4;
    /** 回撤类目标（负值最大化=回撤越小越好）；本仓白名单内仅 max_drawdown。 */
    private static final Set<String> DRAWDOWN_OBJECTIVES = Set.of("max_drawdown");
    private static final double TRADES_RATIO_SOFT = 1.0 / 3.0;
    private static final double TRADES_RATIO_HARD = 0.1;
    private static final int TRADES_DROUGHT_ABS = 3;

    /** 本部署守护 objective 白名单（采纳面校验口径）。 */
    public static final Set<String> SUPPORTED_OBJECTIVES =
            Set.of("sharpe", "annual_return", "max_drawdown");

    private GuardianCheckPolicy() {
    }

    // ── 阈值与判定值 ──

    /** 守护判定阈值（上游 GuardianThresholds dataclass :37-56 同校验）。 */
    public record Thresholds(double watchPct, double retirePct, double maxSoftDrawdown,
                             int kMax, int minNewTradingDays) {

        public static Thresholds of(double watchPct, double retirePct, int kMax) {
            return new Thresholds(watchPct, retirePct, -0.30, kMax, MIN_NEW_TRADING_DAYS);
        }

        public Thresholds {
            if (!(0.0 < watchPct && watchPct < retirePct && retirePct <= 1.0)) {
                throw new IllegalArgumentException(
                        "守护阈值必须满足 0 < watch_pct < retire_pct <= 1 (当前 %s/%s)"
                                .formatted(watchPct, retirePct));
            }
            if (maxSoftDrawdown < -1.0 || maxSoftDrawdown > 0.0) {
                throw new IllegalArgumentException("max_soft_drawdown 必须在 [-1, 0] (回撤为负值)");
            }
            if (kMax < K_SEGMENTS_MIN || kMax > K_SEGMENTS_MAX) {
                throw new IllegalArgumentException(
                        "k_max 必须在 %d-%d 之间".formatted(K_SEGMENTS_MIN, K_SEGMENTS_MAX));
            }
            if (minNewTradingDays < 1) {
                throw new IllegalArgumentException("min_new_trading_days 必须为正");
            }
        }
    }

    /** 三态判定结果（上游 GuardianVerdict :59-63）。 */
    public record Verdict(String status, List<String> reasons, Double degradationPct,
                          boolean incompleteData) {
    }

    /** 目标得分软底线（:66-74）：回撤类 = max_soft_drawdown 口径，其余为 0。 */
    public static double objectiveSoftFloor(String objective) {
        if (!SUPPORTED_OBJECTIVES.contains(objective)) {
            throw new IllegalArgumentException(
                    "守护目标必须在白名单内: " + SUPPORTED_OBJECTIVES);
        }
        return DRAWDOWN_OBJECTIVES.contains(objective) ? -0.30 : 0.0;
    }

    /**
     * 方向感知相对退化（:76-87）：正数=退化；基线 ≤0 数学上失真 → null（判定
     * 退化为只看绝对底线，UI 显示 —）；改进视为 0 退化。
     */
    public static Double degradationPct(double baselineScore, double currentScore) {
        if (baselineScore <= 0.0) {
            return null;
        }
        return Math.max(0.0, (baselineScore - currentScore) / baselineScore);
    }

    /**
     * 一次复验 → 三态判定（:90-156 逐字移植）。优先级：相对退化（retire/watch）
     * → 硬枯竭（可 retire）→ 软底线（只 watch）→ 数据残缺封顶 watch。
     */
    public static Verdict evaluateCheck(String objective, double baselineScore,
                                        int baselineNTrades, Double currentScore,
                                        int currentNTrades, Double worstDrawdown,
                                        Thresholds thresholds, boolean incompleteData,
                                        int missingSegments) {
        List<String> reasons = new ArrayList<>();
        double softFloor = objectiveSoftFloor(objective);
        if (missingSegments > 0) {
            reasons.add(missingSegments + " 个验证段回测失败, 退化程度无法可靠估计");
        }

        Double pct = null;
        if (currentScore != null) {
            pct = degradationPct(baselineScore, currentScore);
            if (pct != null && pct > thresholds.retirePct()) {
                reasons.add(("较基线退化 %.0f%% (超过 %.0f%%)").formatted(
                        pct * 100, thresholds.retirePct() * 100));
            } else if (pct != null && pct > thresholds.watchPct()) {
                reasons.add(("较基线退化 %.0f%% (超过 %.0f%%)").formatted(
                        pct * 100, thresholds.watchPct() * 100));
            }
        }

        boolean hardDrought = false;
        if (baselineNTrades > 0) {
            int droughtFloor = Math.max(TRADES_DROUGHT_ABS,
                    (int) (baselineNTrades * TRADES_RATIO_HARD));
            if (currentNTrades < droughtFloor) {
                hardDrought = true;
                reasons.add("交易数枯竭: 本轮 " + currentNTrades + " < 基线 " + baselineNTrades
                        + " 的硬底线 " + droughtFloor);
            }
        }

        if (!hardDrought) {
            if (currentScore != null && currentScore < softFloor) {
                reasons.add(("%s=%.3f 击穿软底线 %.3f").formatted(objective, currentScore, softFloor));
            }
            if (worstDrawdown != null && worstDrawdown < thresholds.maxSoftDrawdown()) {
                reasons.add(("最差段回撤 %.1f%% 差于 %.0f%%").formatted(
                        worstDrawdown * 100, thresholds.maxSoftDrawdown() * 100));
            }
            if (baselineNTrades > 0) {
                int softFloorTrades = (int) (baselineNTrades * TRADES_RATIO_SOFT);
                if (currentNTrades < softFloorTrades) {
                    reasons.add("交易数 " + currentNTrades + " 低于基线 " + baselineNTrades
                            + " 的 1/3");
                }
            }
        }

        if (reasons.isEmpty()) {
            return new Verdict("healthy", List.of(), pct, incompleteData);
        }
        if (!incompleteData && (hardDrought
                || (pct != null && pct > thresholds.retirePct()))) {
            return new Verdict("retired", List.copyOf(reasons), pct, incompleteData);
        }
        return new Verdict("watch", List.copyOf(reasons), pct, incompleteData);
    }

    // ── 窗口规划与切分 ──

    /** 复验窗口（[start,end] 闭区间自然日）。 */
    public record Window(LocalDate start, LocalDate end) {
    }

    /**
     * 基线之后的新交易日窗口（:159-169）；不足 min_new_trading_days → null
     * （跳过本轮复验——太短窗口切出的稳健分只是噪声，判定只制造假告警）。
     */
    public static Window planNewDataWindow(List<LocalDate> partitions, LocalDate dataAsOf,
                                           int minNewTradingDays) {
        List<LocalDate> fresh = partitions.stream().filter(d -> d.isAfter(dataAsOf)).sorted()
                .toList();
        if (fresh.size() < minNewTradingDays) {
            return null;
        }
        return new Window(fresh.getFirst(), fresh.getLast());
    }

    /** 窗口能切出的最大段数（:172-182）；切不出抛 IllegalArgumentException。 */
    public static int chooseK(LocalDate start, LocalDate end, int kMax) {
        if (kMax < K_SEGMENTS_MIN || kMax > K_SEGMENTS_MAX) {
            throw new IllegalArgumentException(
                    "k_max 必须在 %d-%d 之间".formatted(K_SEGMENTS_MIN, K_SEGMENTS_MAX));
        }
        long span = java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1;
        for (int k = Math.min(kMax, K_SEGMENTS_MAX); k >= K_SEGMENTS_MIN; k--) {
            if (span >= (long) k * MIN_SEGMENT_DAYS) {
                return k;
            }
        }
        throw new IllegalArgumentException(
                ("新数据自然日跨度 %d 天切不出 ≥%d 天的 %d 段验证窗口")
                        .formatted(span, MIN_SEGMENT_DAYS, K_SEGMENTS_MIN));
    }

    /** 等分复验窗口（:185-202；与稳健优化器 split_validation_windows 同算法）。 */
    public static List<Window> splitWindows(LocalDate start, LocalDate end, int k) {
        long span = java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1;
        if (span < (long) k * MIN_SEGMENT_DAYS) {
            throw new IllegalArgumentException("区间太短, 切不出等长验证段");
        }
        List<Window> windows = new ArrayList<>();
        long base = span / k;
        long rem = span % k;
        LocalDate cursor = start;
        for (int i = 0; i < k; i++) {
            long length = base + (i < rem ? 1 : 0);
            LocalDate segEnd = cursor.plusDays(length - 1);
            windows.add(new Window(cursor, segEnd));
            cursor = segEnd.plusDays(1);
        }
        return windows;
    }

    // ── 段聚合 ──

    /**
     * K 段得分稳健分组（robust_optimizer.py:62-80 逐字移植）：None/非有限按
     * -inf 计入诚实降级；{@code R = 0.6×median + 0.4×worst}——中位数扛单段
     * 运气，最差段惩罚「只在一段行情好用」；spread 是过拟合警报。score 为
     * -Infinity 时表示全段缺失（落档前调用方清洗为 null）。
     */
    public record Robust(Double median, Double worst, Double spread, double score) {
    }

    public static Robust robustScore(List<Double> values) {
        List<Double> finite = values.stream()
                .filter(v -> v != null && v == v && Double.isFinite(v))
                .sorted()
                .toList();
        if (finite.isEmpty()) {
            return new Robust(null, null, null, Double.NEGATIVE_INFINITY);
        }
        int n = finite.size();
        double median = n % 2 == 1 ? finite.get(n / 2)
                : (finite.get(n / 2 - 1) + finite.get(n / 2)) / 2;
        double worst = finite.getFirst();
        double spread = finite.getLast() - finite.getFirst();
        return new Robust(median, worst, spread, 0.6 * median + 0.4 * worst);
    }

    /** 末尾连续 watch 判定数（:205-214；连续 ≥2 次在 overview 标记告警）。 */
    public static int consecutiveWatch(List<Map<String, Object>> checks) {
        int count = 0;
        for (int i = checks.size() - 1; i >= 0; i--) {
            Map<String, Object> check = checks.get(i);
            if ("watch".equals(check.get("verdict")) && check.get("error") == null) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }
}
