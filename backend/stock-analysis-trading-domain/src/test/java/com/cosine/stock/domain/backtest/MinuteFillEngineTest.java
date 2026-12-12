package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.market.MinuteKlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 分钟级精确成交口径单元证据（移植 TSP tests/backtest/test_minute_fill.py 的
 * golden 值）：穿越参考线买卖两侧、VWAP 退化（#387 ×100 口径）、分钟触发出场
 * （下一分钟开盘）、触发线反解剔除当根（#388）与端到端「成交价不随当日收盘漂移」
 * 性质回归。
 */
class MinuteFillEngineTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private static final LocalDate D1 = LocalDate.of(2026, 1, 6);
    private static final LocalDate D2 = LocalDate.of(2026, 1, 7);
    private static final LocalDate D3 = LocalDate.of(2026, 1, 8);

    private final BacktestEngine engine = new BacktestEngine();

    /** TSP _sample_minute_df 同款 4 根分钟K（volume 单位手，amount = 价×手×100）。 */
    private static List<MinuteKlineRow> sampleMinuteBars(String symbol, LocalDate date) {
        record Bar(int hour, int minute, double open, double high, double low, double close,
                   double volume) {
        }
        List<Bar> bars = List.of(
                new Bar(9, 31, 10.0, 10.6, 9.9, 10.2, 100),
                new Bar(10, 0, 10.5, 10.7, 10.4, 10.6, 200),
                new Bar(14, 0, 10.8, 10.9, 10.7, 10.85, 150),
                new Bar(14, 57, 10.6, 10.7, 10.5, 10.65, 120));
        return bars.stream().map(b -> new MinuteKlineRow(symbol,
                LocalDateTime.of(date, LocalDateTime.of(2026, 1, 1, b.hour, b.minute).toLocalTime()),
                b.open, b.high, b.low, b.close, b.volume, b.close * b.volume * 100)).toList();
    }

    private static MinuteKlineRow bar(String symbol, LocalDate date, int hour, int minute,
                                      double open, double high, double low, double close,
                                      double volume) {
        return new MinuteKlineRow(symbol, LocalDateTime.of(date, LocalDateTime.of(2026, 1, 1, hour, minute).toLocalTime()),
                open, high, low, close, volume, close * volume * 100);
    }

    /** 按 (symbol, date) 查行的注入缝（测试用静态表）。 */
    private static BacktestEngine.MinuteFillLoader loaderOf(
            Map<String, List<MinuteKlineRow>> byKey) {
        Function<String, String> dateOf = key -> key.substring(key.indexOf('|') + 1);
        return (symbol, date) -> byKey.get(symbol + "|" + date);
    }

    // ── _resolve_minute_fill golden（TSP test_minute_fill.py 直移） ── */

    @Test
    void resolveMinuteFillBuyCrossAboveRefFillsAtOpen() {
        // ref=9.5：首分钟开盘 10.0 已高于参考线 → 按开盘 10.0（TSP golden）
        List<MinuteKlineRow> rows = sampleMinuteBars("A.SZ", D1);
        assertThat(BacktestEngine.resolveMinuteFill(rows, 9.5, "buy")).isCloseTo(10.0,
                within(1e-9));
    }

    @Test
    void resolveMinuteFillSellCrossBelowRefFillsAtOpen() {
        // ref=10.5：首分钟开盘 10.0 已低于参考线 → 按开盘 10.0（TSP golden）
        List<MinuteKlineRow> rows = sampleMinuteBars("A.SZ", D1);
        assertThat(BacktestEngine.resolveMinuteFill(rows, 10.5, "sell")).isCloseTo(10.0,
                within(1e-9));
    }

    @Test
    void resolveMinuteFillVwapDividesVolumeBy100() {
        // 无参考线 → VWAP = Σamount/(Σvolume×100)（#387：缺 ×100 放大 100 倍）
        List<MinuteKlineRow> rows = sampleMinuteBars("A.SZ", D1);
        double totalAmount = rows.stream().mapToDouble(MinuteKlineRow::amount).sum();
        double totalShares = rows.stream().mapToDouble(b -> b.volume() * 100).sum();
        Double vwap = BacktestEngine.resolveMinuteFill(rows, null, "buy");
        assertThat(vwap).isNotNull().isCloseTo(totalAmount / totalShares, within(1e-9));
        assertThat(vwap.doubleValue()).isBetween(10.0, 11.0);   // 量级护栏
    }

    @Test
    void resolveMinuteFillCrossWithoutTouchFillsAtClose() {
        // 参考线 11.5：全天未触及 → 用收盘（信号确认）
        List<MinuteKlineRow> rows = sampleMinuteBars("A.SZ", D1);
        assertThat(BacktestEngine.resolveMinuteFill(rows, 11.5, "buy")).isCloseTo(10.65,
                within(1e-9));
    }

    @Test
    void resolveMinuteFillEmptyReturnsNull() {
        assertThat(BacktestEngine.resolveMinuteFill(List.of(), null, "buy")).isNull();
        assertThat(BacktestEngine.resolveMinuteFill(null, null, "buy")).isNull();
    }

    // ── _resolve_minute_exit_trigger golden ─────────────────────────── */

    @Test
    void minuteExitTriggerUsesNextMinuteOpen() {
        // TSP golden：closes [10.2, 9.9, 9.7]、ref=10.0 → 穿越在 index1 → 下一分钟开盘 9.7
        List<MinuteKlineRow> rows = List.of(
                bar("A.SZ", D2, 9, 31, 10.2, 10.3, 10.1, 10.2, 100),
                bar("A.SZ", D2, 9, 32, 10.1, 10.2, 9.8, 9.9, 100),
                bar("A.SZ", D2, 9, 33, 9.7, 9.8, 9.6, 9.7, 100));
        assertThat(BacktestEngine.resolveMinuteExitTrigger(rows, 10.0)).isCloseTo(9.7,
                within(1e-9));
    }

    @Test
    void minuteExitTriggerWithoutNextBarReturnsNull() {
        // 穿越发生在最后一分钟 → 无下一分钟 → null（挂 pending 次日开盘续卖）
        List<MinuteKlineRow> rows = List.of(
                bar("A.SZ", D2, 9, 31, 10.2, 10.3, 10.1, 10.2, 100),
                bar("A.SZ", D2, 9, 32, 10.1, 10.2, 9.8, 9.9, 100));
        assertThat(BacktestEngine.resolveMinuteExitTrigger(rows, 10.0)).isNull();
    }

    // ── 触发线反解（build_minute_exit_reference #388 剔除当根） ───── */

    @Test
    void exitTriggerReferenceStripsCurrentClose() {
        // TSP golden：close=9.0、ma20=9.95 → 反解触发线 = 10.0
        double[] trigger = MinuteTriggerReference.buildExitTriggerReference(
                new double[] {9.0}, null, null, new double[] {9.95},
                new int[] {0}, new String[] {"signal_ma20_breakdown"});
        assertThat(trigger[0]).isCloseTo(10.0, within(1e-6));
    }

    @Test
    void exitTriggerReferenceSkipsUnsupportedSignalsAndBadValues() {
        // 未命中触发信号集 / 缺均线 / 非正值 → NaN
        double[] trigger = MinuteTriggerReference.buildExitTriggerReference(
                new double[] {9.0, 9.0, 9.0},
                new double[] {10.0, Double.NaN, 10.0}, null, null,
                new int[] {0, 0, 0},
                new String[] {"signal_macd_golden", "signal_ma5_breakdown", "signal_ma_dead_5_20"});
        assertThat(Double.isNaN(trigger[0])).isTrue();       // 非触发信号
        assertThat(Double.isNaN(trigger[1])).isTrue();       // ma5 缺失
        assertThat(Double.isNaN(trigger[2])).isTrue();       // dead_5_20 需 ma5+ma20 双列
    }

    // ── 端到端：成交价不随当日收盘漂移（TSP polars 面板性质回归） ── */

    /** TSP _ma5_panel 同款：前 4 日收盘固定 10，成交日收盘可变；ma5 含当根。 */
    private static BacktestPanel ma5Panel(double fillClose) {
        List<Double> closes = List.of(10.0, 10.0, 10.0, 10.0, fillClose, 10.0);
        BacktestPanel.Builder builder = BacktestPanel.builder();
        double[] ma5 = new double[closes.size()];
        for (int i = 0; i < closes.size(); i++) {
            double close = closes.get(i);
            boolean fillDay = i == 4;
            builder.addRow("A.SZ", D0.plusDays(i),
                    fillDay ? 9.5 : close, fillDay ? 10.6 : close,
                    fillDay ? 9.4 : close, close, 1000.0, 1.0, "甲",
                    false, false, i == 3, false);
            ma5[i] = i < 4 ? Double.NaN
                    : closes.subList(Math.max(0, i - 4), i + 1).stream().mapToDouble(Double::doubleValue).sum() / 5.0;
        }
        builder.referenceColumn("ma5", ma5);
        return builder.build();
    }

    @Test
    void minuteFillEntryPriceIndependentOfCurrentClose() {
        // 成交日（index4）盘中 open=9.5 / high=10.6；参考线 = 前 4 日均值 10.0。
        // 只改当日收盘 c5，成交价必须相同（前视污染回归，TSP golden == 10.0）。
        Map<Double, Double> fills = new HashMap<>();
        for (double c5 : new double[] {10.6, 9.6}) {
            LocalDate fillDate = D0.plusDays(4);
            List<MinuteKlineRow> minute = List.of(
                    bar("A.SZ", fillDate, 9, 31, 9.5, 10.6, 9.4, 9.5, 100),
                    bar("A.SZ", fillDate, 10, 0, 9.5, 10.6, 9.4, 9.5, 100));
            MarketMatrix matrix = MarketMatrixBuilder.build(ma5Panel(c5), 1, 0);
            SimResult result = engine.simulateMarketMatrix(matrix,
                    MatcherConfig.builder()
                            .matching(MatcherConfig.FillPolicy.OPEN_T_PLUS_1)
                            .minuteFill(true)
                            .feesPct(0.0).slippageBps(0.0)
                            .maxPositions(1).maxExposurePct(1.0)
                            .initialCapital(100_000.0)
                            .maxHoldDays(1)
                            .build(),
                    SimulationOptions.DEFAULT, null, null,
                    loaderOf(Map.of("A.SZ|" + fillDate, minute)));
            assertThat(result.trades()).hasSize(1);
            fills.put(c5, result.trades().get(0).entryPrice());
        }
        assertThat(fills.get(10.6)).isCloseTo(fills.get(9.6), within(1e-9));
        assertThat(fills.get(10.6)).isCloseTo(10.0, within(1e-6));
    }

    // ── 信号时序门（b832a9dac：minute_fill 只细化 open_t+1 侧） ────── */

    @Test
    void closeTEntryKeepsDailyCloseEvenWithMinuteData() {
        // close_t 信号 15:00 才确认——同日分钟价对它是前视（修复前 refill 会把
        // 入场细化成同日 VWAP ≈9.175）；出场侧同理保持日K收盘
        MarketMatrix matrix = triggerMatrix();   // D0 入场信号（close_t）+ D2 出场
        Map<String, List<MinuteKlineRow>> minute = Map.of(
                "A.SZ|" + D0, List.of(
                        bar("A.SZ", D0, 9, 31, 9.0, 10.6, 8.9, 9.2, 100),
                        bar("A.SZ", D0, 14, 57, 9.1, 9.3, 9.0, 9.15, 100)),
                "A.SZ|" + D2, List.of(
                        bar("A.SZ", D2, 9, 31, 10.9, 11.0, 10.8, 10.9, 100),
                        bar("A.SZ", D2, 14, 57, 11.1, 11.2, 11.0, 11.15, 100)));
        SimResult result = engine.simulateMarketMatrix(matrix,
                MatcherConfig.builder()
                        .minuteFill(true)
                        .feesPct(0.0).slippageBps(0.0)
                        .maxPositions(1).maxExposurePct(1.0)
                        .initialCapital(1_000_000.0)
                        .build(),
                SimulationOptions.DEFAULT, null, null, loaderOf(minute));
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.entryPrice()).isCloseTo(10.0, within(1e-9));   // 日K收盘
        assertThat(trade.exitPrice()).isCloseTo(10.0, within(1e-9));    // 日K收盘
    }

    @Test
    void closeTEntryDayHighExcludedFromTrailingPeakEvenWithMinuteFill() {
        // b832a9dac：minute_fill 细化不再算盘中成交（上游 _intraday_entry 只认
        // entry_price 逐格覆盖，本仓未移植该覆盖面）→ close_t 建仓当日 high 不进
        // 移动止损峰值（修复前 intradayEntry=true → 峰值 12.0 → 止损线 10.8 →
        // D1 close 10.5 被提前打掉；正确口径峰值=入场价 10.0，10.5 > 9.0 不触发）
        BacktestPanel.Builder builder = BacktestPanel.builder();
        builder.addRow("A.SZ", D0, 10.0, 12.0, 9.9, 10.0, 1000.0, 1.0, "甲",
                false, false, true, false);
        builder.addRow("A.SZ", D1, 10.5, 10.6, 10.4, 10.5, 1000.0, 1.0, "甲",
                false, false, false, false);
        builder.addRow("A.SZ", D2, 10.4, 10.5, 10.3, 10.4, 1000.0, 1.0, "甲",
                false, false, false, true);
        builder.addRow("A.SZ", D3, 10.3, 10.4, 10.2, 10.3, 1000.0, 1.0, "甲",
                false, false, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix,
                MatcherConfig.builder()
                        .minuteFill(true)
                        .trailingStopPct(0.10)
                        .feesPct(0.0).slippageBps(0.0)
                        .maxPositions(1).maxExposurePct(1.0)
                        .initialCapital(1_000_000.0)
                        .build(),
                SimulationOptions.DEFAULT, null, null,
                loaderOf(Map.of("A.SZ|" + D0, sampleMinuteBars("A.SZ", D0))));
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.entryPrice()).isCloseTo(10.0, within(1e-9));
        assertThat(trade.exitDate()).isEqualTo(D2);           // 信号出场，非 trailing
        assertThat(trade.exitReason()).isEqualTo("signal");
    }

    // ── 端到端：signal_next_minute 触发与次日开盘续卖 ───────────────── */

    /** 出场信号日 D2 的分钟触发面板（ma5 参考线在 D2 反解为 10.0）。 */
    private static MarketMatrix triggerMatrix() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        // D0 建仓（close_t）→ D1 持有 → D2 出场信号 → D3 续卖/末日
        builder.addRow("A.SZ", D0, 10.0, 10.0, 10.0, 10.0, 1000.0, 1.0, "甲",
                false, false, true, false);
        builder.addRow("A.SZ", D1, 10.0, 10.0, 10.0, 10.0, 1000.0, 1.0, "甲",
                false, false, false, false);
        builder.addRow("A.SZ", D2, 10.2, 10.3, 9.8, 10.0, 1000.0, 1.0, "甲",
                false, false, false, true);
        builder.addRow("A.SZ", D3, 9.5, 9.8, 9.4, 9.6, 1000.0, 1.0, "甲",
                false, false, false, false);
        double[] ma5 = {Double.NaN, Double.NaN, 10.0, Double.NaN};
        builder.referenceColumn("ma5", ma5);
        return MarketMatrixBuilder.build(builder.build(), 0, 0);
    }

    private static MatcherConfig minuteTriggerConfig() {
        return MatcherConfig.builder()
                .exitFill(MatcherConfig.FillPolicy.SIGNAL_NEXT_MINUTE)
                .minuteFill(true)
                .feesPct(0.0).slippageBps(0.0)
                .maxPositions(1).maxExposurePct(1.0)
                .initialCapital(1_000_000.0)
                .build();
    }

    @Test
    void signalNextMinuteFillsAtNextMinuteOpen() {
        // D2 分钟收盘 10.2 → 9.9 下穿参考线 10.0 → 下一分钟开盘 9.7 成交
        List<MinuteKlineRow> minute = List.of(
                bar("A.SZ", D2, 9, 31, 10.2, 10.3, 10.1, 10.2, 100),
                bar("A.SZ", D2, 9, 32, 10.1, 10.2, 9.8, 9.9, 100),
                bar("A.SZ", D2, 9, 33, 9.7, 9.8, 9.6, 9.7, 100));
        SimResult result = engine.simulateMarketMatrix(triggerMatrix(), minuteTriggerConfig(),
                SimulationOptions.DEFAULT, null, null,
                loaderOf(Map.of("A.SZ|" + D2, minute)));
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.entryDate()).isEqualTo(D0);
        assertThat(trade.entryPrice()).isCloseTo(10.0, within(1e-9));
        assertThat(trade.exitDate()).isEqualTo(D2);
        assertThat(trade.exitPrice()).isCloseTo(9.7, within(1e-9));
        assertThat(trade.exitReason()).isEqualTo("signal");
        assertThat(result.stats().execution().get("sell_minute_trigger_fallback")).isEqualTo(0L);
    }

    @Test
    void signalNextMinuteWithoutCrossingFallsBackToNextDayOpen() {
        // D2 分钟全程未下穿 → 挂 pending（sell_minute_trigger_fallback=1）→
        // D3 次日开盘 9.5 续卖
        List<MinuteKlineRow> minute = List.of(
                bar("A.SZ", D2, 9, 31, 10.2, 10.3, 10.1, 10.2, 100),
                bar("A.SZ", D2, 9, 32, 10.1, 10.2, 10.0, 10.1, 100));
        SimResult result = engine.simulateMarketMatrix(triggerMatrix(), minuteTriggerConfig(),
                SimulationOptions.DEFAULT, null, null,
                loaderOf(Map.of("A.SZ|" + D2, minute)));
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.exitDate()).isEqualTo(D3);
        assertThat(trade.exitPrice()).isCloseTo(9.5, within(1e-9));
        assertThat(trade.exitReason()).isEqualTo("signal");
        assertThat(result.stats().execution().get("sell_minute_trigger_fallback")).isEqualTo(1L);
    }

    @Test
    void minuteFillWithoutMinuteDataFallsBackToDailyPrice() {
        // 注入缝无数据 → 诚实退日K口径（与 minute_fill=false 同成交价）
        SimResult result = engine.simulateMarketMatrix(triggerMatrix(), minuteTriggerConfig(),
                SimulationOptions.DEFAULT, null, null, (symbol, date) -> null);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.exitDate()).isEqualTo(D3);
        assertThat(trade.exitPrice()).isCloseTo(9.5, within(1e-9));   // D3 开盘续卖
        assertThat(result.stats().execution().get("sell_minute_trigger_fallback")).isEqualTo(1L);
    }

    // ── independent 路径：VWAP 入场细化 ─────────────────────────────── */

    @Test
    void independentMinuteFillRefinesEntryToVwap() {
        // 无参考线（无 ma 列）→ VWAP 细化入场价。b832a9dac 时序门后细化只发生在
        // open_t+1 次日执行侧：entryDelay=1 → fill 日 = D1，细化读 D1 分钟K
        BacktestPanel.Builder builder = BacktestPanel.builder();
        builder.addRow("A.SZ", D0, 10.0, 10.0, 10.0, 10.0, 1000.0, 1.0, "甲",
                false, false, true, false);
        builder.addRow("A.SZ", D1, 11.0, 11.0, 11.0, 11.0, 1000.0, 1.0, "甲",
                false, false, false, false);
        builder.addRow("A.SZ", D2, 11.0, 11.0, 11.0, 11.0, 1000.0, 1.0, "甲",
                false, false, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 1, 0);
        List<MinuteKlineRow> minute = List.of(
                bar("A.SZ", D1, 9, 31, 10.0, 10.2, 9.9, 10.0, 100),
                bar("A.SZ", D1, 10, 0, 10.6, 10.8, 10.5, 10.7, 100),
                bar("A.SZ", D1, 14, 0, 11.0, 11.1, 10.9, 11.0, 100));
        SimResult result = engine.simulateIndependentMarketMatrix(matrix, 1,
                MatcherConfig.builder()
                        .entryFill(MatcherConfig.FillPolicy.OPEN_T_PLUS_1)
                        .minuteFill(true)
                        .feesPct(0.0).slippageBps(0.0)
                        .maxHoldDays(1)
                        .build(),
                SimulationOptions.DEFAULT, null, null,
                loaderOf(Map.of("A.SZ|" + D1, minute)));
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        double expectedVwap = minute.stream().mapToDouble(b -> b.close() * b.volume() * 100).sum()
                / (minute.stream().mapToDouble(b -> b.volume() * 100).sum());
        // TradeRecord 落账 pyRound(·, 4)（TSP round(entry_price, 4) 同口径）
        assertThat(trade.entryPrice()).isCloseTo(NumericCompat.pyRound(expectedVwap, 4),
                within(1e-9));
        assertThat(trade.exitPrice()).isCloseTo(11.0, within(1e-9));   // D2 日K收盘
    }

    // ── 矩阵构建：触发线覆写 stripped-MA ────────────────────────────── */

    @Test
    void matrixBuilderAppliesTriggerReferenceOnExitCells() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        builder.addRow("A.SZ", D0, 9.0, 9.0, 9.0, 9.0, 1000.0, 1.0, "甲",
                false, false, false, true);
        builder.addRow("A.SZ", D1, 10.0, 10.0, 10.0, 10.0, 1000.0, 1.0, "甲",
                false, false, false, false);
        boolean[] exit = {true, false};
        builder.exitSignalColumn("signal_ma20_breakdown", exit);
        // ma5 优先级高于 ma20：stripped 参考取 ma5 线，触发线覆写为 ma20 反解
        builder.referenceColumn("ma5", new double[] {10.0, Double.NaN});
        builder.referenceColumn("ma20", new double[] {9.95, Double.NaN});
        // minuteExitTrigger=true → 出场格参考列 = ma20 反解触发线 (20×9.95−9)/19 = 10.0
        MarketMatrix triggered = MarketMatrixBuilder.build(builder.build(), 0, 0, true);
        assertThat(triggered.referencePrice(0, 0)).isCloseTo(10.0, within(1e-6));
        // 关闭 → stripped-MA 按 ma5 优先：(5×10 − 9)/4 = 10.25
        MarketMatrix plain = MarketMatrixBuilder.build(builder.build(), 0, 0, false);
        assertThat(plain.referencePrice(0, 0)).isCloseTo(10.25, within(1e-6));
    }

    @Test
    void exitTriggerReferenceDeadCrossLine() {
        // ma_dead_5_20 反解线：x = close + (20/3)(ma20 − ma5)（与 stripped 不同式）
        double[] trigger = MinuteTriggerReference.buildExitTriggerReference(
                new double[] {9.5}, new double[] {10.0}, null, new double[] {10.1},
                new int[] {0}, new String[] {"signal_ma_dead_5_20"});
        assertThat(trigger[0]).isCloseTo(9.5 + 20.0 / 3.0 * (10.1 - 10.0), within(1e-9));
    }
}
