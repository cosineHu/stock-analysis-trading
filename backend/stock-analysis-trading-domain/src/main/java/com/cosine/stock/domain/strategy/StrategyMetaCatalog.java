package com.cosine.stock.domain.strategy;

import java.util.List;
import java.util.Map;

/**
 * 内置策略元数据目录（checkpoint §二十八，M2 A1「META 未接线」收口）：
 * TSP vendored {@code strategy/seeds/*.py} 的 META 展示面字段（tags / scoring /
 * order 域 limit + ENTRY_SIGNALS / EXIT_SIGNALS / STOP_LOSS / MAX_HOLD_DAYS）
 * Java 侧对偶，数据由上游 seeds 逐文件转写生成（生成器直读，零手工转写）。
 *
 * <p><b>只投影展示面，不改运行语义</b>：tags/entry_signals/exit_signals/
 * stop_loss/max_hold_days/display_limit/scoring 经 StrategyDetail 投影给前端
 * （Settings 对话框 SignalPicker/ScoringEditor/风控卡据此显示真值）；
 * 运行链 score 计算仍为预留位（StrategySignal.score=null，M2 偏差 A1 诚实
 * 边界——scoring 求值面为独立票）。缺档（research_only 等）→ null，调用方
 * 回契约默认值。
 *
 * <p><b>asset_types（checkpoint §三十五）</b>：上游 seeds META 声明的求值资产面
 * （["stock"] 缺省 / ["stock","etf"] 13 只）逐文件转写——screener 目录过滤
 * （/strategies?asset_type=）与 run_all 默认策略集按此裁剪；run_preset 不设硬门
 * （上游同：对 ETF 数据面跑 stock-only 策略 = 条件不可满足自然 0 行，非造数）。
 */
public final class StrategyMetaCatalog {

    /** 单策略元数据（上游 META 展示面字段对偶）。 */
    public record Meta(String id,
                       List<String> tags,
                       List<String> entrySignals,
                       List<String> exitSignals,
                       double stopLoss,
                       Integer maxHoldDays,
                       Integer displayLimit,
                       Map<String, Double> scoring,
                       List<String> assetTypes) {

        /** 声明支持 ETF 求值面（上游 META asset_types 含 "etf" 同语义）。 */
        public boolean etfCapable() {
            return assetTypes.contains("etf");
        }
    }

    // 包内可见（同包测试逐条对拍 §三十五 asset_types 面）
    static final List<Meta> ALL = List.of(
        entry("active_limit_gene",
                List.of("涨停", "活跃", "股性"),
                List.of("signal_active_limit_gene"),
                List.of("signal_active_gene_cool"),
                -0.08D,
                25,
                100,
                scoring("limit_up_count_60d", 0.4, "momentum_20d", 0.3, "turnover_ratio_5d", 0.3)),
        entry("boll_breakout",
                List.of("布林", "突破"),
                List.of("signal_boll_breakout_upper"),
                List.of("signal_boll_breakdown_lower"),
                -0.06D,
                15,
                100,
                scoring("vol_ratio_5d", 0.4, "change_pct", 0.3, "momentum_20d", 0.3),
                List.of("stock", "etf")),
        entry("breakout_new_high_60d",
                List.of("突破", "新高"),
                List.of("signal_breakout_high_60d"),
                List.of("signal_break_ma20_lose"),
                -0.07D,
                20,
                100,
                scoring("momentum_20d", 0.4, "vol_ratio_5d", 0.3, "change_pct", 0.3),
                List.of("stock", "etf")),
        entry("broken_board_recovery",
                List.of("涨停", "反包"),
                List.of("signal_limit_up"),
                List.of("signal_ma20_breakdown"),
                -0.06D,
                10,
                100,
                scoring("change_pct", 0.4, "vol_ratio_5d", 0.3, "momentum_5d", 0.3)),
        entry("bullish_alignment",
                List.of("均线", "多头"),
                List.of("signal_ma_golden_5_20", "signal_ma_golden_20_60"),
                List.of("signal_ma_dead_5_20", "signal_ma20_breakdown"),
                -0.06D,
                20,
                100,
                scoring("momentum_60d", 0.4, "momentum_20d", 0.3, "turnover_rate", 0.3),
                List.of("stock", "etf")),
        entry("consecutive_limit_ups",
                List.of("涨停", "连板"),
                List.of("signal_limit_up"),
                List.of(),
                -0.05D,
                5,
                100,
                scoring("consecutive_limit_ups", 0.5, "change_pct", 0.3, "amount", 0.2)),
        entry("high_turnover_surge",
                List.of("换手率", "放量", "资金"),
                List.of("signal_volume_surge"),
                List.of("signal_ma20_breakdown"),
                -0.05D,
                10,
                50,
                scoring("turnover_rate", 0.4, "change_pct", 0.3, "momentum_5d", 0.3)),
        entry("limit_up_momentum",
                List.of("涨停", "连板", "接力"),
                List.of("signal_limit_up"),
                List.of(),
                -0.05D,
                5,
                50,
                scoring("consecutive_limit_ups", 0.4, "change_pct", 0.3, "amount", 0.3)),
        entry("long_lower_shadow_reversal",
                List.of("K线形态", "超跌", "反转"),
                List.of("signal_long_lower_shadow"),
                List.of("signal_ma5_lose_after_shadow"),
                -0.05D,
                10,
                100,
                scoring("momentum_20d", 0.3, "vol_ratio_5d", 0.4, "change_pct", 0.3)),
        entry("low_volatility_leader",
                List.of("低波动", "龙头"),
                List.of("signal_ma20_breakout"),
                List.of("signal_ma20_breakdown"),
                -0.05D,
                30,
                100,
                scoring("momentum_60d", 0.4, "momentum_20d", 0.3, "turnover_rate", 0.3),
                List.of("stock", "etf")),
        entry("ma_convergence_breakout",
                List.of("均线", "粘合", "突破"),
                List.of("signal_ma_convergence_breakout"),
                List.of("signal_ma10_lose"),
                -0.06D,
                15,
                100,
                scoring("vol_ratio_5d", 0.4, "change_pct", 0.3, "momentum_20d", 0.3),
                List.of("stock", "etf")),
        entry("ma_golden_cross",
                List.of("均线", "金叉"),
                List.of("signal_ma_golden_5_20"),
                List.of("signal_ma_dead_5_20"),
                -0.06D,
                15,
                100,
                scoring("momentum_20d", 0.5, "vol_ratio_5d", 0.3, "change_pct", 0.2),
                List.of("stock", "etf")),
        entry("macd_below_zero_revival",
                List.of("MACD", "背离", "超跌"),
                List.of("signal_macd_below_zero_revival"),
                List.of("signal_macd_golden_above_zero"),
                -0.06D,
                20,
                100,
                scoring("momentum_20d", 0.4, "change_pct", 0.3, "vol_ratio_5d", 0.3)),
        entry("macd_golden",
                List.of("MACD", "金叉", "放量"),
                List.of("signal_macd_golden"),
                List.of("signal_macd_dead"),
                -0.07D,
                20,
                100,
                scoring("momentum_60d", 0.4, "vol_ratio_5d", 0.3, "change_pct", 0.3),
                List.of("stock", "etf")),
        entry("n_day_low_reversal",
                List.of("反转", "新低"),
                List.of("signal_n_day_low"),
                List.of("signal_ma20_breakdown"),
                -0.06D,
                15,
                100,
                scoring("change_pct", 0.4, "vol_ratio_5d", 0.3, "momentum_5d", 0.3),
                List.of("stock", "etf")),
        entry("near_limit_up",
                List.of("涨停", "追涨"),
                List.of(),
                List.of("signal_ma20_breakdown"),
                -0.05D,
                5,
                50,
                scoring("change_pct", 0.5, "amount", 0.3, "momentum_5d", 0.2)),
        entry("oversold_bounce",
                List.of("超跌", "反弹", "RSI"),
                List.of(),
                List.of("signal_ma20_breakdown"),
                -0.05D,
                15,
                100,
                scoring("change_pct", 0.3, "vol_ratio_5d", 0.3, "momentum_5d", 0.2, "rsi_14", 0.2),
                List.of("stock", "etf")),
        entry("oversold_reversal",
                List.of("超跌", "反弹", "RSI"),
                List.of(),
                List.of("signal_ma20_breakdown"),
                -0.05D,
                15,
                50,
                scoring("change_pct", 0.4, "rsi_14", 0.3, "vol_ratio_5d", 0.3)),
        entry("platform_consolidation_breakout",
                List.of("形态", "平台", "突破"),
                List.of("signal_platform_breakout"),
                List.of("signal_platform_fail_ma20"),
                -0.06D,
                15,
                100,
                scoring("vol_ratio_5d", 0.4, "momentum_20d", 0.3, "change_pct", 0.3)),
        entry("pullback_ma20_bounce",
                List.of("回踩", "均线", "反弹"),
                List.of("signal_ma_golden_5_20"),
                List.of("signal_ma20_breakdown", "signal_ma_dead_5_20"),
                -0.05D,
                15,
                50,
                scoring("momentum_60d", 0.4, "change_pct", 0.3, "momentum_20d", 0.3)),
        entry("pullback_to_support",
                List.of("回踩", "支撑"),
                List.of("signal_ma_golden_5_20"),
                List.of("signal_ma20_breakdown"),
                -0.05D,
                20,
                100,
                scoring("momentum_60d", 0.4, "momentum_20d", 0.3, "turnover_rate", 0.3),
                List.of("stock", "etf")),
        entry("rsi_midline_pullback",
                List.of("RSI", "趋势", "低吸"),
                List.of("signal_rsi_midline_pullback"),
                List.of("signal_rsi_midline_fail"),
                -0.06D,
                15,
                100,
                scoring("momentum_20d", 0.4, "up_days_20d", 0.3, "vol_ratio_5d", 0.3),
                List.of("stock", "etf")),
        entry("strong_open",
                List.of("高开", "强势"),
                List.of(),
                List.of("signal_ma20_breakdown"),
                -0.05D,
                10,
                50,
                scoring("change_pct", 0.4, "amplitude", 0.2, "amount", 0.4)),
        entry("trend_breakout",
                List.of("趋势", "突破", "放量"),
                List.of("signal_n_day_high"),
                List.of("signal_ma20_breakdown"),
                -0.08D,
                20,
                100,
                scoring("momentum_60d", 0.4, "vol_ratio_5d", 0.3, "change_pct", 0.3),
                List.of("stock", "etf")),
        entry("volume_price_surge",
                List.of("量价", "突破"),
                List.of("signal_ma20_breakout"),
                List.of("signal_ma20_breakdown"),
                -0.06D,
                15,
                100,
                scoring("vol_ratio_5d", 0.4, "change_pct", 0.3, "momentum_20d", 0.3),
                List.of("stock", "etf"))
    );

    private StrategyMetaCatalog() {
    }

    /** 策略元数据（缺档 → null，调用方回契约默认）。 */
    public static Meta metaFor(String strategyId) {
        for (Meta meta : ALL) {
            if (meta.id().equals(strategyId)) {
                return meta;
            }
        }
        return null;
    }

    private static Map<String, Double> scoring(Object... alternating) {
        var out = new java.util.LinkedHashMap<String, Double>();
        for (int i = 0; i + 1 < alternating.length; i += 2) {
            out.put((String) alternating[i], ((Number) alternating[i + 1]).doubleValue());
        }
        return Map.copyOf(out);
    }

    private static Meta entry(String id, List<String> tags, List<String> entrySignals,
                              List<String> exitSignals, double stopLoss,
                              Integer maxHoldDays, Integer displayLimit,
                              Map<String, Double> scoring) {
        return entry(id, tags, entrySignals, exitSignals, stopLoss, maxHoldDays,
                displayLimit, scoring, List.of("stock"));
    }

    private static Meta entry(String id, List<String> tags, List<String> entrySignals,
                              List<String> exitSignals, double stopLoss,
                              Integer maxHoldDays, Integer displayLimit,
                              Map<String, Double> scoring, List<String> assetTypes) {
        return new Meta(id, tags, entrySignals, exitSignals, stopLoss, maxHoldDays,
                displayLimit, scoring, assetTypes);
    }
}
