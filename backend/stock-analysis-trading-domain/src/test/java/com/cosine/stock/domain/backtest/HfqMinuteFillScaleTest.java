package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.market.MinuteKlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * hfq × minute_fill 的 scale 双向换算（M151，上游 _refill/_minute_trigger_price 的
 * reference/scale、precise*scale 同式）：分钟K是交易所（原始）口径，hfq 面板价 =
 * 交易所价 × scale——参考线除以 scale 回交易所口径比对，细化价乘回 scale 落面板
 * 空间；逐笔展示价/额回交易所口径（independent 路径同一批补齐 M150 尾）。
 *
 * <p>锁法：同一份 fixture（分钟K固定为交易所价）跑 qfq/scale=2 两遍——若参考线
 * 未除 scale（拿面板价比原始分钟价）穿越判定全错、细化价不乘 scale（面板空间
 * 少 scale 倍）则双口径立刻失配。
 */
class HfqMinuteFillScaleTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private static final LocalDate D1 = LocalDate.of(2026, 1, 6);
    private static final LocalDate D2 = LocalDate.of(2026, 1, 7);
    private static final double SCALE = 2.0;
    private static final LocalDate[] DAYS = {D0, LocalDate.of(2026, 1, 6), D2,
            LocalDate.of(2026, 1, 8)};

    private final BacktestEngine engine = new BacktestEngine();

    private static MinuteKlineRow bar(LocalDate date, int minute, double open, double high,
                                      double low, double close, double volume) {
        return new MinuteKlineRow("A.SZ",
                LocalDateTime.of(date, LocalDateTime.of(2026, 1, 1, 9, minute).toLocalTime()),
                open, high, low, close, volume, close * volume * 100);
    }

    /** 按 (symbol, date) 查行的注入缝（测试用静态表，分钟价为交易所口径）。 */
    private static BacktestEngine.MinuteFillLoader loaderOf(
            Map<String, List<MinuteKlineRow>> byKey) {
        Function<String, String> dateOf = key -> key.substring(key.indexOf('|') + 1);
        return (symbol, date) -> byKey.get(symbol + "|" + date);
    }

    /** 四日平底面板（交易所基准价 10.0）：D0 入场信号（entryDelay=1 → fill 日
     * = D1，b832a9dac 时序门后 minute_fill 只细化次日执行侧）、可选 D2 出场信号；
     * 价格按 scale 缩放。 */
    private static MarketMatrix flatPanel(double scale, boolean exitAtD2, String referenceName,
                                          double[] referenceValues) {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        if (scale != 1.0) {
            builder.hfq(true);
        }
        for (int i = 0; i < DAYS.length; i++) {
            builder.addRow("A.SZ", DAYS[i],
                    10.0 * scale, 10.0 * scale, 10.0 * scale, 10.0 * scale,
                    1000.0, 1.0, "甲", false, false, i == 0, exitAtD2 && i == 2, scale);
        }
        if (referenceName != null) {
            double[] scaled = new double[referenceValues.length];
            for (int i = 0; i < referenceValues.length; i++) {
                scaled[i] = Double.isNaN(referenceValues[i])
                        ? Double.NaN : referenceValues[i] * scale;
            }
            builder.referenceColumn(referenceName, scaled);
        }
        return MarketMatrixBuilder.build(builder.build(), 1, 0);
    }

    /** 同上并补 signal_ma20_breakdown 出场信号列（minuteExitTrigger=true 覆写触发线）。 */
    private static MarketMatrix triggerPanel(double scale) {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        if (scale != 1.0) {
            builder.hfq(true);
        }
        for (int i = 0; i < DAYS.length; i++) {
            // 行级 exit 掩码驱动 matrix.exit；信号列只承担 id 标注与触发线覆写
            builder.addRow("A.SZ", DAYS[i],
                    10.0 * scale, 10.0 * scale, 10.0 * scale, 10.0 * scale,
                    1000.0, 1.0, "甲", false, false, i == 0, i == 2, scale);
        }
        builder.exitSignalColumn("signal_ma20_breakdown",
                new boolean[] {false, false, true, false});
        double[] ma20 = new double[DAYS.length];
        for (int i = 0; i < DAYS.length; i++) {
            ma20[i] = i == 2 ? 10.0 * scale : Double.NaN;
        }
        builder.referenceColumn("ma20", ma20);
        // minuteExitTrigger=true → 出场格参考列被反解触发线覆写
        return MarketMatrixBuilder.build(builder.build(), 1, 0, true);
    }

    /** 交易所口径固定分钟K（两口径共用同一份；fill 日 = D1）。 */
    private static final Map<String, List<MinuteKlineRow>> ENTRY_BARS = Map.of(
            "A.SZ|" + D1, List.of(
                    bar(D1, 31, 9.8, 9.9, 9.7, 9.85, 100),
                    bar(D1, 32, 9.85, 9.9, 9.8, 9.9, 100)));

    @Test
    void hfqBuyRefillMatchesQfqInExchangeSpace() {
        // fill 日（D1）参考线 = stripped ma5 = (5×10 − 10)/4 = 10.0（交易所口径）；
        // 分钟K全天未触及 10.0 → 按末分钟收盘 9.9 细化（≠ 日K收盘 10.0，证明分钟
        // 数据被消费）。b832a9dac 时序门后细化只发生在 open_t+1 次日执行侧
        MarketMatrix qfqMatrix = flatPanel(1.0, true, "ma5",
                new double[] {Double.NaN, 10.0, Double.NaN, Double.NaN});
        MarketMatrix hfqMatrix = flatPanel(SCALE, true, "ma5",
                new double[] {Double.NaN, 10.0, Double.NaN, Double.NaN});
        MatcherConfig config = MatcherConfig.builder()
                .entryFill(MatcherConfig.FillPolicy.OPEN_T_PLUS_1)
                .exitFill(MatcherConfig.FillPolicy.CLOSE_T)
                .minuteFill(true)
                .feesPct(0.0).slippageBps(0.0)
                .maxPositions(1).maxExposurePct(1.0)
                .initialCapital(100_000.0)
                .build();
        TradeRecord qfq = engine.simulateMarketMatrix(qfqMatrix, config,
                SimulationOptions.DEFAULT, null, null, loaderOf(ENTRY_BARS)).trades().get(0);
        TradeRecord hfq = engine.simulateMarketMatrix(hfqMatrix, config,
                SimulationOptions.DEFAULT, null, null, loaderOf(ENTRY_BARS)).trades().get(0);

        // 交易所口径成交价：两口径同价且确为分钟细化价（日K收盘是 10.0）
        assertThat(qfq.entryPrice()).isCloseTo(9.9, within(1e-9));
        assertThat(hfq.entryPrice()).isCloseTo(qfq.entryPrice(), within(1e-9));
        // 出场（D2 close_t，无分钟数据）诚实退日K口径，两口径同为交易所价
        assertThat(qfq.exitPrice()).isCloseTo(10.0, within(1e-9));
        assertThat(hfq.exitPrice()).isCloseTo(qfq.exitPrice(), within(1e-9));
        // 手数/金额三面对齐，份额差 scale 倍
        assertThat(hfq.lots()).isCloseTo(qfq.lots(), within(1e-9));
        assertThat(hfq.entryValue()).isCloseTo(qfq.entryValue(), within(0.02));
        assertThat(hfq.exitValue()).isCloseTo(qfq.exitValue(), within(0.02));
        assertThat(hfq.shares() * SCALE).isCloseTo(qfq.shares(), within(1e-6));
    }

    @Test
    void hfqMinuteTriggerMatchesQfqInExchangeSpace() {
        // D2 出场参考线 = ma20 反解 = (20×10 − 10)/19 = 10.0；分钟收盘 10.1 → 9.9
        // 下穿 → 下一分钟开盘 9.8 触发成交（面板空间 = 9.8×scale）
        MatcherConfig config = MatcherConfig.builder()
                .entryFill(MatcherConfig.FillPolicy.OPEN_T_PLUS_1)
                .exitFill(MatcherConfig.FillPolicy.SIGNAL_NEXT_MINUTE)
                .minuteFill(true)
                .feesPct(0.0).slippageBps(0.0)
                .maxPositions(1).maxExposurePct(1.0)
                .initialCapital(100_000.0)
                .build();
        List<MinuteKlineRow> exitBars = List.of(
                bar(D2, 31, 10.15, 10.2, 10.1, 10.1, 100),
                bar(D2, 32, 10.05, 10.1, 9.95, 9.9, 100),
                bar(D2, 33, 9.8, 9.85, 9.75, 9.8, 100));
        SimResult qfq = engine.simulateMarketMatrix(triggerPanel(1.0), config,
                SimulationOptions.DEFAULT, null, null, loaderOf(Map.of("A.SZ|" + D2, exitBars)));
        SimResult hfq = engine.simulateMarketMatrix(triggerPanel(SCALE), config,
                SimulationOptions.DEFAULT, null, null, loaderOf(Map.of("A.SZ|" + D2, exitBars)));

        TradeRecord qfqTrade = qfq.trades().get(0);
        TradeRecord hfqTrade = hfq.trades().get(0);
        // 触发确实发生（未挂 pending 退化为次日开盘续卖）
        assertThat(qfqTrade.exitDate()).isEqualTo(D2);
        assertThat(qfq.stats().execution().get("sell_minute_trigger_fallback")).isEqualTo(0L);
        assertThat(hfq.stats().execution().get("sell_minute_trigger_fallback")).isEqualTo(0L);
        // 交易所口径触发价：两口径同价且确为分钟触发价（日K收盘是 10.0）
        assertThat(qfqTrade.exitPrice()).isCloseTo(9.8, within(1e-9));
        assertThat(hfqTrade.exitPrice()).isCloseTo(qfqTrade.exitPrice(), within(1e-9));
        assertThat(hfqTrade.entryPrice()).isCloseTo(qfqTrade.entryPrice(), within(1e-9));
        assertThat(hfqTrade.entryValue()).isCloseTo(qfqTrade.entryValue(), within(0.02));
        assertThat(hfqTrade.exitValue()).isCloseTo(qfqTrade.exitValue(), within(0.02));
        assertThat(hfqTrade.shares() * SCALE).isCloseTo(qfqTrade.shares(), within(1e-6));
    }

    @Test
    void hfqIndependentMinuteFillRecordsExchangeSpace() {
        // independent 路径（M151 补 M150 尾）：无参考线 → VWAP 细化入场（open_t+1
        // 次日执行侧，b832a9dac 时序门）；逐笔价/额回交易所口径——两口径的成交价/
        // 金额/pnl 比率三面相等
        MatcherConfig config = MatcherConfig.builder()
                .entryFill(MatcherConfig.FillPolicy.OPEN_T_PLUS_1)
                .minuteFill(true)
                .feesPct(0.0).slippageBps(0.0)
                .maxHoldDays(1)
                .build();
        TradeRecord qfq = engine.simulateIndependentMarketMatrix(flatPanel(1.0, false, null, null),
                1, config, SimulationOptions.DEFAULT, null, null,
                loaderOf(ENTRY_BARS)).trades().get(0);
        TradeRecord hfq = engine.simulateIndependentMarketMatrix(flatPanel(SCALE, false, null, null),
                1, config, SimulationOptions.DEFAULT, null, null,
                loaderOf(ENTRY_BARS)).trades().get(0);

        // 无参考线 → VWAP = Σamount/(Σvol×100) = 9.875
        List<MinuteKlineRow> bars = ENTRY_BARS.values().iterator().next();
        double expectedVwap = bars.stream().mapToDouble(MinuteKlineRow::amount).sum()
                / bars.stream().mapToDouble(b -> b.volume() * 100).sum();
        assertThat(qfq.entryPrice()).isCloseTo(expectedVwap, within(1e-9));
        assertThat(hfq.entryPrice()).isCloseTo(qfq.entryPrice(), within(1e-9));
        // 出场回交易所口径（D2 日K收盘 = 10.0，max_hold_days=1）
        assertThat(qfq.exitPrice()).isCloseTo(10.0, within(1e-9));
        assertThat(hfq.exitPrice()).isCloseTo(qfq.exitPrice(), within(1e-9));
        // 金额与 pnl 比率三面对齐（panel 比率 ×total 原样保持复权记账口径）
        assertThat(hfq.entryValue()).isCloseTo(qfq.entryValue(), within(1e-9));
        assertThat(hfq.exitValue()).isCloseTo(qfq.exitValue(), within(1e-9));
        assertThat(hfq.pnlPct()).isCloseTo(qfq.pnlPct(), within(1e-12));
    }
}
