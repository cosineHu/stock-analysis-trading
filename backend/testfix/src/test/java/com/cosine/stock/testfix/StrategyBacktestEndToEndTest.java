package com.cosine.stock.testfix;

import com.cosine.stock.domain.backtest.MarketMatrix;
import com.cosine.stock.domain.backtest.MatcherConfig;
import com.cosine.stock.domain.backtest.NumericCompat;
import com.cosine.stock.domain.backtest.SimResult;
import com.cosine.stock.domain.backtest.StrategyBacktestService;
import com.cosine.stock.domain.backtest.TradeRecord;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 策略回测端到端（票02 验收：从真实 enriched fixture 数据把 builtin 策略跑成完整回测，
 * domain 内全流程，不依赖 HTTP）。
 *
 * <p>数据面 = 票01 enriched 15 列 + 票02 趋势族指标 + instruments 名称表（20 标的 ×
 * 241 交易日，含 ST/科创板/北交所/停牌缺口/除权形态）；策略面 = 注册表 builtin
 * （factor_rank_research 截面评分 + ma_golden_cross 窗口信号）。编排走
 * {@link StrategyBacktestService#run}（信号加载 → 掩码合并 → 锁标志现算 → score/ma
 * 参考列物化 → 矩阵 → 引擎）。验收点：
 * <ul>
 *   <li>builtin 策略产完整 SimResult（曲线/逐笔/per-symbol）；</li>
 *   <li>掩码 OR 合并：双策略矩阵 entry/exit 逐格 = 单策略矩阵之并；</li>
 *   <li>ma 参考价物化：全格 referencePrice = ma5→ma10→ma20 首个有限正值剔除当根收盘
 *       （float32；#388 口径）；</li>
 *   <li>score 降序买入：逐日候选按 (score 降序、asset 升序) 稳定序的前缀可从矩阵+配置
 *       独立复算，与实际成交一致（槽位/同日回买/停牌/一字板闸门全部计入）。</li>
 * </ul>
 */
@Execution(ExecutionMode.SAME_THREAD)
final class StrategyBacktestEndToEndTest {

    private static final String FACTOR_RANK = "factor_rank_research";
    private static final String MA_GOLDEN = "ma_golden_cross";

    /** 与 StrategySignalsGoldenTest 受控参数一致（manifest.expected_signals 口径）。 */
    private static final Map<String, StrategyParams> PARAMS = Map.of(FACTOR_RANK,
            StrategyParams.of(
                    StrategyRegistry.withBuiltinDefaults().get(FACTOR_RANK).paramsSchema(),
                    Map.of("entry_score", 70.0, "exit_score", 40.0, "top_rank", 20,
                            "scoring", Map.of("momentum_20d", 0.4, "vol_ratio_5d", 0.3,
                                    "change_pct", 0.3),
                            "directions", Map.of())));

    static Map<String, TreeMap<LocalDate, StrategyBar>> bars;
    static StrategyBacktestService.PanelData data;

    @BeforeAll
    static void load() {
        bars = loadBars();
        Map<String, String> names = Fixtures.instrumentNames();
        Map<String, List<StrategyBar>> bySymbol = new TreeMap<>();
        bars.forEach((symbol, grid) -> bySymbol.put(symbol, List.copyOf(grid.values())));
        data = new StrategyBacktestService.PanelData(bySymbol, names);
    }

    /** enriched 15 列 + 趋势族指标 → per-symbol (date → bar) 有序网格。 */
    private static Map<String, TreeMap<LocalDate, StrategyBar>> loadBars() {
        GoldenTable enriched = Fixtures.enrichedExpected();
        GoldenTable trend = Fixtures.expectedIndicators();
        Map<String, TreeMap<LocalDate, StrategyBar>> grid = new TreeMap<>();
        for (String key : enriched.keys()) {
            String symbol = (String) enriched.value(key, "symbol");
            LocalDate date = (LocalDate) enriched.value(key, "date");
            EnrichedRow row = new EnrichedRow(symbol, date,
                    num(enriched.value(key, "open")), num(enriched.value(key, "high")),
                    num(enriched.value(key, "low")), num(enriched.value(key, "close")),
                    optNum(enriched.value(key, "volume")), optNum(enriched.value(key, "amount")),
                    num(enriched.value(key, "raw_close")), num(enriched.value(key, "raw_high")),
                    num(enriched.value(key, "raw_low")), optNum(enriched.value(key, "turnover_rate")),
                    lng(enriched.value(key, "consecutive_limit_ups")),
                    lng(enriched.value(key, "consecutive_limit_downs")), null);
            TrendBasicIndicators t = new TrendBasicIndicators(
                    optNum(trend.value(key, "ma5")), optNum(trend.value(key, "ma10")),
                    optNum(trend.value(key, "ma20")), optNum(trend.value(key, "ma30")),
                    optNum(trend.value(key, "ma60")), optNum(trend.value(key, "vol_ma5")),
                    optNum(trend.value(key, "vol_ratio_5d")), optNum(trend.value(key, "change_pct")));
            grid.computeIfAbsent(symbol, k -> new TreeMap<>())
                    .put(date, new StrategyBar(row, t, null, null));
        }
        return grid;
    }

    private static double num(Object v) {
        return ((Number) Objects.requireNonNull(v)).doubleValue();
    }

    private static Double optNum(Object v) {
        return v == null ? null : ((Number) v).doubleValue();
    }

    private static long lng(Object v) {
        return ((Number) Objects.requireNonNull(v)).longValue();
    }

    /** 编排请求（open_t+1 默认口径、5 槽 80% 敞口，留足现金/整手余量）。 */
    private static StrategyBacktestService.StrategyBacktestRequest request(
            String... strategies) {
        return StrategyBacktestService.StrategyBacktestRequest.builder()
                .data(data)
                .registry(StrategyRegistry.withBuiltinDefaults())
                .entryStrategies(strategies)
                .exitStrategies(strategies)
                .params(PARAMS)
                .matcher(MatcherConfig.builder()
                        .matching(MatcherConfig.FillPolicy.OPEN_T_PLUS_1)
                        .maxPositions(5)
                        .maxExposurePct(0.8)
                        .initialCapital(2_000_000.0)
                        .build())
                .build();
    }

    @Test
    void builtinStrategyRunsFullBacktestOnRealEnrichedFixture() {
        SimResult result = StrategyBacktestService.run(request(FACTOR_RANK));
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(request(FACTOR_RANK));
        // 完整回测：真信号、真成交、三视图产物齐备
        assertThat(matrix.hasAnyEntry()).isTrue();
        assertThat(result.trades()).isNotEmpty();
        assertThat(result.equityCurve()).hasSize(matrix.timeCount());
        assertThat(result.drawdownCurve()).hasSize(matrix.timeCount());
        assertThat(result.perSymbolStats()).isNotEmpty();
        assertThat(result.stats().nTrades()).isEqualTo((long) result.trades().size());
        // 撮合纪律：成交格全部可交易（停牌拒单）
        for (TradeRecord trade : result.trades()) {
            assertThat(trade.entryScore()).as("factor_rank 评分 ∈ (0,100]").isBetween(0.0, 100.0);
        }
        // 停牌拒单：成交 entry/exit 当日格 tradable（标的日期轴内）
        for (TradeRecord trade : result.trades()) {
            int t = timeIndexOf(matrix, trade.entryDate());
            int a = assetIndexOf(matrix, trade.symbol());
            assertThat(matrix.tradable(t, a)).isTrue();
        }
    }

    @Test
    void maskMergeUnionsTwoStrategyChannels() {
        MarketMatrix union = StrategyBacktestService.prepareMatrix(
                request(MA_GOLDEN, FACTOR_RANK));
        MarketMatrix onlyGolden = StrategyBacktestService.prepareMatrix(request(MA_GOLDEN));
        MarketMatrix onlyFactor = StrategyBacktestService.prepareMatrix(request(FACTOR_RANK));
        assertThat(union.timeCount()).isEqualTo(onlyGolden.timeCount());
        assertThat(union.assetCount()).isEqualTo(onlyGolden.assetCount());
        long unionEntries = 0;
        long goldenEntries = 0;
        long factorEntries = 0;
        for (int t = 0; t < union.timeCount(); t++) {
            for (int a = 0; a < union.assetCount(); a++) {
                boolean expectedEntry = onlyGolden.entry(t, a) || onlyFactor.entry(t, a);
                assertThat(union.entry(t, a)).as("entry[%d,%d] = OR 合并", t, a)
                        .isEqualTo(expectedEntry);
                boolean expectedExit = onlyGolden.exit(t, a) || onlyFactor.exit(t, a);
                assertThat(union.exit(t, a)).as("exit[%d,%d] = OR 合并", t, a)
                        .isEqualTo(expectedExit);
                unionEntries += union.entry(t, a) ? 1 : 0;
                goldenEntries += onlyGolden.entry(t, a) ? 1 : 0;
                factorEntries += onlyFactor.entry(t, a) ? 1 : 0;
            }
        }
        assertThat(goldenEntries).isGreaterThan(0);
        assertThat(factorEntries).isGreaterThan(0);
        assertThat(unionEntries).isGreaterThanOrEqualTo(Math.max(goldenEntries, factorEntries));
    }

    @Test
    void maReferencePriceMaterializedFirstFinitePositiveInOrder() {
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(request(FACTOR_RANK));
        for (int t = 0; t < matrix.timeCount(); t++) {
            LocalDate date = LocalDate.parse(matrix.timestampLabel(t));
            for (int a = 0; a < matrix.assetCount(); a++) {
                StrategyBar bar = bars.get(matrix.symbol(a)).get(date);
                if (bar == null) {
                    continue; // 停牌缺口格无行情
                }
                Double expected = strippedMaReference(bar, (float) matrix.close(t, a));
                if (expected == null) {
                    assertThat(matrix.referencePrice(t, a)).as("无参考列 → NaN")
                            .isNaN();
                } else {
                    assertThat(matrix.referencePrice(t, a))
                            .as("%s@%s referencePrice", matrix.symbol(a), date)
                            .isEqualTo((double) (float) expected.doubleValue());
                }
            }
        }
    }

    @Test
    void scoreDescendingSelectionVerifiedInTrades() {
        StrategyBacktestService.StrategyBacktestRequest request = request(FACTOR_RANK);
        MarketMatrix matrix = StrategyBacktestService.prepareMatrix(request);
        int maxPositions = request.matcher().maxPositions();
        SimResult result = StrategyBacktestService.run(request);

        // 独立复算逐日买入序：候选按 (score 降序、asset 升序) 稳定排序，依次过
        // 同日回买/停牌/一字板闸门后取前 slots 个
        Set<Integer> held = new LinkedHashSet<>();
        List<TradeRecord> trades = result.trades();
        for (int t = 0; t < matrix.timeCount() - 1; t++) { // 末日不入场（引擎闸门）
            LocalDate date = LocalDate.parse(matrix.timestampLabel(t));
            Set<Integer> soldToday = new LinkedHashSet<>();
            for (TradeRecord trade : trades) {
                if (trade.exitDate().equals(date)) {
                    held.remove(assetIndexOf(matrix, trade.symbol()));
                    soldToday.add(assetIndexOf(matrix, trade.symbol()));
                }
            }
            List<int[]> candidates = new ArrayList<>(); // {assetId}
            for (int a = 0; a < matrix.assetCount(); a++) {
                if (!matrix.entry(t, a) || held.contains(a) || soldToday.contains(a)) {
                    continue;
                }
                if (!matrix.tradable(t, a) || !(validPrice(matrix.open(t, a)))) {
                    continue; // buy_suspended / buy_invalid_price
                }
                if (onePriceLimit(matrix, t, a)) {
                    continue; // buy_limit_up
                }
                candidates.add(new int[] {a});
            }
            final int timeId = t; // lambda 捕获（循环变量非 effectively final）
            candidates.sort(Comparator.comparingDouble((int[] c) ->
                    -matrix.score(Math.max(matrix.entrySignalTime(timeId, c[0]), 0), c[0])));
            int slots = maxPositions - held.size();
            Set<Integer> expectedBought = new LinkedHashSet<>();
            for (int i = 0; i < Math.min(slots, candidates.size()); i++) {
                expectedBought.add(candidates.get(i)[0]);
            }
            Set<Integer> actualBought = new LinkedHashSet<>();
            for (TradeRecord trade : trades) {
                if (trade.entryDate().equals(date)) {
                    int a = assetIndexOf(matrix, trade.symbol());
                    actualBought.add(a);
                    // 逐笔 entry_score = 信号源行 score 经 pyRound(·, 2)（引擎 TradeRecord 口径）
                    int src = matrix.entrySignalTime(t, a);
                    if (src >= 0) {
                        assertThat(trade.entryScore())
                                .as("%s %s entry_score = 信号源行 score", trade.symbol(), date)
                                .isEqualTo(NumericCompat.pyRound(matrix.score(src, a), 2));
                    }
                }
            }
            assertThat(actualBought).as("%s 买入集 = score 降序前缀（槽位 %d）", date, slots)
                    .isEqualTo(expectedBought);
            held.addAll(actualBought);
        }
    }

    private static boolean validPrice(double value) {
        return Double.isFinite(value) && value > 0;
    }

    /** 引擎同款一字板判定（锁标志 + OHLC 四价一致，容差 max(|close|×1e-4, 0.01)）。 */
    private static boolean onePriceLimit(MarketMatrix matrix, int t, int a) {
        if (!matrix.tradable(t, a)) {
            return false;
        }
        double open = matrix.open(t, a);
        double high = matrix.high(t, a);
        double low = matrix.low(t, a);
        double close = matrix.close(t, a);
        if (!(validPrice(open) && validPrice(high) && validPrice(low) && validPrice(close))) {
            return false;
        }
        double max = Math.max(Math.max(open, high), Math.max(low, close));
        double min = Math.min(Math.min(open, high), Math.min(low, close));
        return matrix.limitUpLocked(t, a) && max - min <= Math.max(Math.abs(close) * 1e-4, 0.01);
    }

    /**
     * 矩阵参考价期望（与 MarketMatrixBuilder 同口径）：ma 列按 ma5→ma10→ma20
     * 顺序取首个有限正值并<b>代数剔除当根收盘</b>（stripped = (window×maN − close)/
     * (window−1)，#388 口径）；剔除后非有限/非正则顺延下一列；全列无效 → null（NaN）。
     */
    private static Double strippedMaReference(StrategyBar bar, float closeF32) {
        Double[] values = {bar.ma5(), bar.ma10(), bar.ma20()};
        int[] windows = {5, 10, 20};
        for (int i = 0; i < values.length; i++) {
            Double v = values[i];
            if (v == null || !Double.isFinite(v) || v <= 0) {
                continue;
            }
            float valueF32 = (float) v.doubleValue();
            double stripped = ((double) windows[i] * (double) valueF32 - (double) closeF32)
                    / (double) (windows[i] - 1);
            if (Double.isFinite(stripped) && stripped > 0) {
                return (double) (float) stripped;
            }
        }
        return null;
    }

    private static int timeIndexOf(MarketMatrix matrix, LocalDate date) {
        for (int t = 0; t < matrix.timeCount(); t++) {
            if (matrix.timestampLabel(t).equals(date.toString())) {
                return t;
            }
        }
        throw new IllegalStateException("date not in matrix: " + date);
    }

    private static int assetIndexOf(MarketMatrix matrix, String symbol) {
        for (int a = 0; a < matrix.assetCount(); a++) {
            if (matrix.symbol(a).equals(symbol)) {
                return a;
            }
        }
        throw new IllegalStateException("symbol not in matrix: " + symbol);
    }
}
