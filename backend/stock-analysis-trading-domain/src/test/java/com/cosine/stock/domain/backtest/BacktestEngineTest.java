package com.cosine.stock.domain.backtest;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 撮合引擎口径单元证据（T+1 四要素 / 费用 / 风控退出 / 选项开关 / 蒙卡确定性）。
 * 场景均为手工构造的小矩阵，期望值手算；与 TSP Python 的逐笔对拍由
 * testfix {@code BacktestGoldenTest} 承担（spec Testing Decisions 三接缝）。
 */
class BacktestEngineTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);
    private static final LocalDate D1 = LocalDate.of(2026, 1, 6);
    private static final LocalDate D2 = LocalDate.of(2026, 1, 7);
    private static final LocalDate D3 = LocalDate.of(2026, 1, 8);

    private final BacktestEngine engine = new BacktestEngine();

    /** OHLC 同价 bar（volume=1000 → tradable）。 */
    private static void addBar(BacktestPanel.Builder builder, LocalDate date, double price,
                               boolean entry, boolean exit) {
        builder.addRow("A.SZ", date, price, price, price, price, 1000.0, null, "甲",
                false, false, entry, exit);
    }

    private MatcherConfig zeroCostConfig() {
        return MatcherConfig.builder()
                .feesPct(0.0).slippageBps(0.0)
                .maxPositions(1).maxExposurePct(1.0)
                .initialCapital(1_000_000.0)
                .build();
    }

    /** open_t+1 口径（配合 delay=1 矩阵）：不触发 close_t 封板禁买闸。 */
    private MatcherConfig zeroCostOpenNextConfig() {
        return MatcherConfig.builder()
                .feesPct(0.0).slippageBps(0.0)
                .matching(MatcherConfig.FillPolicy.OPEN_T_PLUS_1)
                .maxPositions(1).maxExposurePct(1.0)
                .initialCapital(1_000_000.0)
                .build();
    }

    // ── 成交口径（T+1 要素一：close_t / open_t+1） ───────────────────

    @Test
    void closeTFillsAtSignalDayClose() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        addBar(builder, D1, 11.0, false, false);
        addBar(builder, D2, 12.0, false, true);
        addBar(builder, D3, 11.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.entryDate()).isEqualTo(D0);
        assertThat(trade.exitDate()).isEqualTo(D2);
        assertThat(trade.entryPrice()).isEqualTo(10.0);
        assertThat(trade.exitPrice()).isEqualTo(12.0);
        assertThat(trade.pnlPct()).isCloseTo(0.2, within(1e-12));
        assertThat(trade.duration()).isEqualTo(2);
        assertThat(trade.exitReason()).isEqualTo("signal");
        assertThat(trade.shares()).isEqualTo(100_000.0);
        // 净值曲线：收盘估值（100_000 股 × close，现金 0）
        assertThat(result.equityCurve()).hasSize(4);
        assertThat(result.equityCurve().get(0).value()).isEqualTo(1_000_000.0);
        assertThat(result.equityCurve().get(1).value()).isEqualTo(1_100_000.0);
        assertThat(result.equityCurve().get(2).value()).isEqualTo(1_200_000.0);
        assertThat(result.stats().totalReturn()).isCloseTo(0.2, within(1e-12));
        assertThat(result.stats().nTrades()).isEqualTo(1L);
    }

    @Test
    void openTPlus1ShiftsSignalToNextOpen() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        addBar(builder, D1, 11.0, false, false);
        addBar(builder, D2, 12.0, false, true);
        addBar(builder, D3, 11.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 1, 1);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        // 入场 = D1 开盘 11；出场信号 D2 → 右移 D3 开盘 11
        assertThat(trade.entryDate()).isEqualTo(D1);
        assertThat(trade.entryPrice()).isEqualTo(11.0);
        assertThat(trade.exitDate()).isEqualTo(D3);
        assertThat(trade.exitPrice()).isEqualTo(11.0);
        assertThat(trade.pnlPct()).isCloseTo(0.0, within(1e-12));
        // 信号日期记信号源行
        assertThat(trade.entrySignalDate()).isEqualTo(D0);
        assertThat(trade.exitSignalDate()).isEqualTo(D2);
    }

    // ── 一字板禁买/禁卖（T+1 要素三） ────────────────────────────────

    @Test
    void oneWordLimitUpBlocksBuy() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        // D1 一字涨停（四价一致 + 锁标志）→ 延迟入场被拒
        builder.addRow("A.SZ", D1, 11.0, 11.0, 11.0, 11.0, 1000.0, null, "甲",
                true, false, false, false);
        addBar(builder, D2, 12.0, false, true);
        addBar(builder, D3, 12.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 1, 1);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostOpenNextConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).isEmpty();
        assertThat(result.stats().execution()).containsEntry("buy_limit_up", 1L);
        // 对照：锁标志在但 OHLC 不一致 → 可买（spread 0.1 > 容差 0.01）
        BacktestPanel.Builder builder2 = BacktestPanel.builder();
        addBar(builder2, D0, 10.0, true, false);
        builder2.addRow("A.SZ", D1, 11.0, 11.05, 10.95, 11.0, 1000.0, null, "甲",
                true, false, false, false);
        addBar(builder2, D2, 12.0, false, true);
        addBar(builder2, D3, 12.0, false, false);
        MarketMatrix matrix2 = MarketMatrixBuilder.build(builder2.build(), 1, 1);
        SimResult result2 = engine.simulateMarketMatrix(matrix2, zeroCostOpenNextConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result2.trades()).hasSize(1);
        assertThat(result2.stats().execution()).containsEntry("buy_limit_up", 0L);
    }

    @Test
    void toleranceBoundaryKeepsOneWordVerdict() {
        // spread 恰为容差 0.01（close=11 → max(0.0011, 0.01)=0.01）→ 仍判一字禁买
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        builder.addRow("A.SZ", D1, 11.0, 11.005, 11.0, 11.0, 1000.0, null, "甲",
                true, false, false, false);
        addBar(builder, D2, 12.0, false, true);
        addBar(builder, D3, 12.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 1, 1);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.stats().execution()).containsEntry("buy_limit_up", 1L);
    }

    @Test
    void oneWordLimitDownBlocksSellAndCarriesPendingToNextDay() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        // D1 卖出信号撞上一字跌停 → 挂 pending；D2 续卖
        builder.addRow("A.SZ", D1, 9.0, 9.0, 9.0, 9.0, 1000.0, null, "甲",
                false, true, false, true);
        addBar(builder, D2, 8.8, false, false);
        addBar(builder, D3, 8.9, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.exitDate()).isEqualTo(D2);
        assertThat(trade.exitPrice()).isEqualTo(8.8);
        assertThat(trade.exitReason()).isEqualTo("signal");
        assertThat(trade.blockedExitDays()).isEqualTo(1);
        // 受阻卖出沿用最初触发日的信号日期
        assertThat(trade.exitSignalDate()).isEqualTo(D1);
        assertThat(result.stats().execution()).containsEntry("sell_limit_down", 1L);
        assertThat(result.stats().pendingExitPositions()).isEqualTo(0L);
    }

    @Test
    void closeTLimitLockBlocksTailSealBuy() {
        // close_t 收盘封板（锁标志在但 OHLC 不一致——尾盘封板形态）禁买：
        // 旧实现只拦一字板，此处按涨停价「成交」虚增收益（TSP #388 修复口径）
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, false, false);
        builder.addRow("A.SZ", D1, 11.0, 11.05, 10.95, 11.0, 1000.0, null, "甲",
                true, false, true, false);
        addBar(builder, D2, 12.0, false, false);
        addBar(builder, D3, 12.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).isEmpty();
        assertThat(result.stats().execution()).containsEntry("buy_limit_up", 1L);

        // 对照：open_t+1 按次日开盘成交，不受 close_t 封板闸限制
        MarketMatrix shifted = MarketMatrixBuilder.build(builder.build(), 1, 1);
        SimResult openNext = engine.simulateMarketMatrix(shifted, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(openNext.trades()).hasSize(1);
        assertThat(openNext.trades().get(0).entryDate()).isEqualTo(D2);
        assertThat(openNext.trades().get(0).entryPrice()).isEqualTo(12.0);
    }

    @Test
    void closeTLimitLockBlocksTailSealSell() {
        // close_t 收盘封死跌停（锁标志在但 OHLC 不一致——尾盘封板形态）禁卖：
        // 旧实现只拦一字板，此处按跌停收盘价「卖出」现实中卖队排不出去，
        // 带止损策略的亏损被系统性低估（TSP 16ece4686 涨停拒买的镜像修复）。
        // 日内风控线（override 盘中价）是封板前穿越成交，不受此闸——另行对照。
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        // D1 卖出信号 + 跌停锁标志，但 OHLC 有振幅（尾盘封板，非一字）
        builder.addRow("A.SZ", D1, 9.2, 9.3, 8.9, 9.0, 1000.0, null, "甲",
                false, true, false, true);
        addBar(builder, D2, 8.8, false, false);
        addBar(builder, D3, 8.9, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        // 收盘封死跌停当日不成交，递延到 D2 第一个可卖日
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.exitDate()).isEqualTo(D2);
        assertThat(trade.exitPrice()).isEqualTo(8.8);
        assertThat(trade.blockedExitDays()).isEqualTo(1);
        assertThat(result.stats().execution()).containsEntry("sell_limit_down", 1L);

        // 对照：同一形态但无跌停锁标志（正常尾盘回落）→ close_t 当日 D1 即卖出
        BacktestPanel.Builder plain = BacktestPanel.builder();
        addBar(plain, D0, 10.0, true, false);
        plain.addRow("A.SZ", D1, 9.2, 9.3, 8.9, 9.0, 1000.0, null, "甲",
                false, false, false, true);
        addBar(plain, D2, 8.8, false, false);
        addBar(plain, D3, 8.9, false, false);
        SimResult noLock = engine.simulateMarketMatrix(
                MarketMatrixBuilder.build(plain.build(), 0, 0), zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(noLock.trades()).hasSize(1);
        assertThat(noLock.trades().get(0).exitDate()).isEqualTo(D1);
        assertThat(noLock.trades().get(0).blockedExitDays()).isZero();
    }

    @Test
    void pendingExitForceClosedAtEndOfCandidates() {
        // independent 路径：卖出信号连续撞一字跌停至候选期末 → 旧实现静默丢弃，
        // 新口径期末按末日价格强制落账（force 跳过可卖性闸门，blocked_exit_days 保留）
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        builder.addRow("A.SZ", D1, 9.0, 9.0, 9.0, 9.0, 1000.0, null, "甲",
                false, true, false, true);
        builder.addRow("A.SZ", D2, 8.1, 8.1, 8.1, 8.1, 1000.0, null, "甲",
                false, true, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateIndependentMarketMatrix(matrix, 1, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.exitDate()).isEqualTo(D2);
        assertThat(trade.exitPrice()).isEqualTo(8.1);
        assertThat(trade.exitReason()).isEqualTo("signal");
        assertThat(trade.blockedExitDays()).isEqualTo(2);
        assertThat(result.stats().execution()).containsEntry("sell_limit_down", 2L);
    }

    // ── 停牌拒单（T+1 要素四） ───────────────────────────────────────

    @Test
    void suspendedDayBlocksSellUntilResumption() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        // 停牌 = 零量 + 四价同价 → tradable=false，卖出信号受阻
        builder.addRow("A.SZ", D1, 10.0, 10.0, 10.0, 10.0, 0.0, null, "甲",
                false, false, false, true);
        addBar(builder, D2, 9.5, false, false);
        addBar(builder, D3, 9.6, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.exitDate()).isEqualTo(D2);
        assertThat(trade.blockedExitDays()).isEqualTo(1);
        assertThat(result.stats().execution()).containsEntry("sell_suspended", 1L);
    }

    @Test
    void suspendedEntryRejected() {
        // D0 正常有信号；D1 停牌（零量 + 四价同价）→ open_t+1 延迟入场落在停牌日被拒
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        builder.addRow("A.SZ", D1, 10.0, 10.0, 10.0, 10.0, 0.0, null, "甲",
                false, false, false, false);
        addBar(builder, D2, 10.2, false, false);
        addBar(builder, D3, 10.3, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 1, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).isEmpty();
        assertThat(result.stats().execution()).containsEntry("buy_suspended", 1L);
    }

    // ── 当日卖出禁当日回买（T+1 要素二） ─────────────────────────────

    @Test
    void sameDayReentryRejected() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        // D1：入场信号 + 卖出信号同日（close_t）→ 持仓卖出后 sold_today 拒回买
        addBar(builder, D1, 11.0, true, true);
        addBar(builder, D2, 12.0, false, false);
        addBar(builder, D3, 12.5, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.stats().execution()).containsEntry("buy_same_day_reentry", 1L);
        assertThat(result.trades()).hasSize(1);
        assertThat(result.trades().get(0).exitDate()).isEqualTo(D1);
    }

    // ── 费用口径（佣金回退 fees_pct / 印花税 / 滑点） ─────────────────

    @Test
    void costModelCommissionFallbackAndSplitLegs() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        addBar(builder, D1, 11.0, false, false);
        addBar(builder, D2, 12.0, false, true);
        addBar(builder, D3, 12.0, false, false);
        MatcherConfig fallback = MatcherConfig.builder()
                .feesPct(0.0002).slippageBps(5.0)
                .maxPositions(1).initialCapital(1_000_000.0)
                .build();
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, fallback, SimulationOptions.DEFAULT);
        TradeRecord trade = result.trades().get(0);
        // 成本在两腿价值上乘法生效：pnl = 1.2×(1-0.0007)/(1+0.0007) - 1 = 0.198321
        assertThat(trade.pnlPct()).isCloseTo(0.198321, within(1e-9));
        assertThat(fallback.buyCostPct()).isCloseTo(0.0007, within(1e-15));
        assertThat(fallback.sellCostPct()).isCloseTo(0.0007, within(1e-15));
        MatcherConfig split = MatcherConfig.builder()
                .commissionPct(0.0003).stampTaxPct(0.001).slippageBps(5.0)
                .maxPositions(1).initialCapital(1_000_000.0)
                .build();
        assertThat(split.buyCostPct()).isCloseTo(0.0008, within(1e-15));
        assertThat(split.sellCostPct()).isCloseTo(0.0018, within(1e-15));
        SimResult result2 = engine.simulateMarketMatrix(matrix, split, SimulationOptions.DEFAULT);
        // pnl = 1.2×(1-0.0018)/(1+0.0008) - 1 = 0.196882
        assertThat(result2.trades().get(0).pnlPct()).isCloseTo(0.196882, within(1e-9));
    }

    // ── 风控退出与到期 ────────────────────────────────────────────────

    @Test
    void maxHoldForcesExit() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        addBar(builder, D1, 10.5, false, false);
        addBar(builder, D2, 10.8, false, false);
        addBar(builder, D3, 11.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        MatcherConfig config = MatcherConfig.builder()
                .feesPct(0.0).slippageBps(0.0)
                .maxPositions(1).maxHoldDays(2).initialCapital(1_000_000.0)
                .build();
        SimResult result = engine.simulateMarketMatrix(matrix, config, SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        assertThat(result.trades().get(0).exitReason()).isEqualTo("max_hold");
        assertThat(result.trades().get(0).exitDate()).isEqualTo(D2);
        assertThat(result.trades().get(0).duration()).isEqualTo(2);
    }

    @Test
    void stopLossExitsAtLinePriceOrOpen() {
        // 盘中跌破止损线 → 按线价成交（entry 10 → line 9.5）
        BacktestPanel.Builder builder = BacktestPanel.builder();
        builder.addRow("A.SZ", D0, 10.0, 10.0, 10.0, 10.0, 1000.0, null, "甲",
                false, false, true, false);
        builder.addRow("A.SZ", D1, 9.8, 9.9, 9.4, 9.45, 1000.0, null, "甲",
                false, false, false, false);
        builder.addRow("A.SZ", D2, 9.4, 9.5, 9.3, 9.35, 1000.0, null, "甲",
                false, false, false, false);
        builder.addRow("A.SZ", D3, 9.4, 9.4, 9.4, 9.4, 1000.0, null, "甲",
                false, false, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        MatcherConfig config = MatcherConfig.builder()
                .feesPct(0.0).slippageBps(0.0)
                .stopLossPct(0.05)
                .maxPositions(1).initialCapital(1_000_000.0)
                .build();
        SimResult result = engine.simulateMarketMatrix(matrix, config, SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.exitReason()).isEqualTo("stop_loss");
        assertThat(trade.exitDate()).isEqualTo(D1);
        assertThat(trade.exitPrice()).isEqualTo(9.5);
        // 开盘已破线 → 按开盘价成交
        BacktestPanel.Builder builder2 = BacktestPanel.builder();
        builder2.addRow("A.SZ", D0, 10.0, 10.0, 10.0, 10.0, 1000.0, null, "甲",
                false, false, true, false);
        builder2.addRow("A.SZ", D1, 9.3, 9.4, 9.2, 9.25, 1000.0, null, "甲",
                false, false, false, false);
        builder2.addRow("A.SZ", D2, 9.3, 9.3, 9.3, 9.3, 1000.0, null, "甲",
                false, false, false, false);
        builder2.addRow("A.SZ", D3, 9.3, 9.3, 9.3, 9.3, 1000.0, null, "甲",
                false, false, false, false);
        MarketMatrix matrix2 = MarketMatrixBuilder.build(builder2.build(), 0, 0);
        SimResult result2 = engine.simulateMarketMatrix(matrix2, config, SimulationOptions.DEFAULT);
        assertThat(result2.trades().get(0).exitPrice()).isEqualTo(9.3);
    }

    // ── 槽位竞争与 score ─────────────────────────────────────────────

    @Test
    void slotContentionPicksHigherScore() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        builder.addRow("A.SZ", D0, 10.0, 10.0, 10.0, 10.0, 1000.0, 1.0, "甲",
                false, false, true, false);
        builder.addRow("B.SZ", D0, 20.0, 20.0, 20.0, 20.0, 1000.0, 3.0, "乙",
                false, false, true, false);
        builder.addRow("A.SZ", D1, 10.0, 10.0, 10.0, 10.0, 1000.0, 1.0, "甲",
                false, false, true, false);
        builder.addRow("B.SZ", D1, 20.0, 20.0, 20.0, 20.0, 1000.0, 3.0, "乙",
                false, false, false, false);
        builder.addRow("A.SZ", D2, 11.0, 11.0, 11.0, 11.0, 1000.0, 1.0, "甲",
                false, false, false, true);
        builder.addRow("B.SZ", D2, 21.0, 21.0, 21.0, 21.0, 1000.0, 3.0, "乙",
                false, false, false, true);
        builder.addRow("A.SZ", D3, 11.0, 11.0, 11.0, 11.0, 1000.0, 1.0, "甲",
                false, false, false, false);
        builder.addRow("B.SZ", D3, 21.0, 21.0, 21.0, 21.0, 1000.0, 3.0, "乙",
                false, false, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        MatcherConfig config = MatcherConfig.builder()
                .feesPct(0.0).slippageBps(0.0)
                .maxPositions(1).initialCapital(1_000_000.0)
                .build();
        SimResult result = engine.simulateMarketMatrix(matrix, config, SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        assertThat(result.trades().get(0).symbol()).isEqualTo("B.SZ");
        assertThat(result.trades().get(0).entryScore()).isEqualTo(3.0);
        assertThat(result.stats().execution()).containsEntry("buy_no_slot", 1L);
    }

    // ── independent 路径（mode=full） ────────────────────────────────

    @Test
    void independentPathExecutesEveryCandidateWithFixedLot() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        addBar(builder, D1, 11.0, false, false);
        addBar(builder, D2, 12.0, false, true);
        addBar(builder, D3, 11.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateIndependentMarketMatrix(matrix, 1, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.shares()).isEqualTo(100.0);
        assertThat(trade.lots()).isEqualTo(1.0);
        assertThat(trade.entryValue()).isEqualTo(1000.0);
        assertThat(trade.exitValue()).isEqualTo(1200.0);
        assertThat(trade.pnlPct()).isCloseTo(0.2, within(1e-12));
        // 样本收益曲线：等权 1.0 起步，仅出场日有值；无组合资金语义（无 cash/exposure）
        assertThat(result.equityCurve()).hasSize(1);
        assertThat(result.equityCurve().get(0).date()).isEqualTo("2026-01-07");
        assertThat(result.equityCurve().get(0).value()).isCloseTo(1.2, within(1e-9));
        assertThat(result.equityCurve().get(0).cash()).isNull();
        assertThat(result.equityCurve().get(0).exposure()).isNull();
        assertThat(result.stats().mode()).isEqualTo("full");
        assertThat(result.stats().avgReturn()).isCloseTo(0.2, within(1e-12));
        assertThat(result.stats().marketMatrixShape()).containsExactly(4, 1);
    }

    @Test
    void gatesWithoutEntryReturnEmptyResults() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, false, false);
        addBar(builder, D1, 11.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).isEmpty();
        assertThat(result.stats().error()).isEqualTo("no data or no signals");
        SimResult independent = engine.simulateIndependentMarketMatrix(matrix, 0, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(independent.stats().error()).isEqualTo("no executable trades");
        assertThat(independent.stats().nTrades()).isEqualTo(0L);
        assertThat(independent.stats().marketMatrixShape()).containsExactly(2, 1);
    }

    // ── SimulationOptions 开关 ───────────────────────────────────────

    @Test
    void simulationOptionsSuppressExpensiveArtifacts() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        addBar(builder, D1, 11.0, false, false);
        addBar(builder, D2, 12.0, false, true);
        addBar(builder, D3, 11.0, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimulationOptions options = new SimulationOptions(false, false, false, false, false);
        SimResult result = engine.simulateMarketMatrix(matrix, zeroCostConfig(), options);
        assertThat(result.trades()).isEmpty();
        assertThat(result.equityCurve()).isEmpty();
        assertThat(result.drawdownCurve()).isEmpty();
        assertThat(result.perSymbolStats()).isEmpty();
        // 统计仍按全量交易计算
        assertThat(result.stats().nTrades()).isEqualTo(1L);
        assertThat(result.stats().mcMaxddP50()).isNull();
        assertThat(result.stats().totalReturn()).isCloseTo(0.2, within(1e-12));
    }

    // ── 蒙卡确定性 ───────────────────────────────────────────────────

    @Test
    void monteCarloDeterministicAndGuarded() {
        double[] pnls = {0.1, -0.05, 0.2, -0.1, 0.05, 0.15, -0.02, 0.08};
        double[] first = BacktestEngine.mcDrawdownPercentiles(pnls, BacktestEngine.MONTE_CARLO_SIMS);
        double[] second = BacktestEngine.mcDrawdownPercentiles(pnls, BacktestEngine.MONTE_CARLO_SIMS);
        assertThat(first[0]).isEqualTo(second[0]);
        assertThat(first[1]).isEqualTo(second[1]);
        assertThat(first[0]).isNegative();
        assertThat(first[1]).isLessThanOrEqualTo(first[0]);
        // 样本 < 3 → 无统计意义（null 语义 = NaN）
        double[] degenerate = BacktestEngine.mcDrawdownPercentiles(new double[] {0.1, -0.1}, 1000);
        assertThat(degenerate[0]).isNaN();
        assertThat(degenerate[1]).isNaN();
        // 内存护栏：单调微涨序列零回撤，p50 == p95 == 0
        double[] big = new double[4000];
        for (int i = 0; i < big.length; i++) {
            big[i] = 0.001;
        }
        double[] guarded = BacktestEngine.mcDrawdownPercentiles(big, 100000);
        assertThat(guarded[0]).isEqualTo(0.0);
        assertThat(guarded[1]).isEqualTo(0.0);
    }

    // ── legacy _calc_stats 口径锁定 ──────────────────────────────────

    @Test
    void legacyCalcStatsHandComputed() {
        List<TradeRecord> trades = new ArrayList<>();
        trades.add(trade(0.2, 2));
        trades.add(trade(-0.1, 1));
        SimStats stats = BacktestEngine.calcStats(trades, 1_000_000.0, D0, D2, false);
        assertThat(stats.totalReturn()).isCloseTo(0.08, within(1e-12));
        assertThat(stats.maxDrawdown()).isCloseTo(-0.1, within(1e-12));
        assertThat(stats.winRate()).isCloseTo(0.5, within(1e-12));
        assertThat(stats.avgWin()).isCloseTo(0.2, within(1e-12));
        assertThat(stats.avgLoss()).isCloseTo(0.1, within(1e-12));
        assertThat(stats.profitFactor()).isCloseTo(2.0, within(1e-12));
        // Sharpe = mean/stdSample×√252（ddof=1 样本口径，TSP L3460）：
        // 3.7416573867739413 → pyRound 2 位 = 3.74（ddof=0 旧值 5.29）
        assertThat(stats.sharpe()).isCloseTo(3.74, within(1e-9));
        assertThat(stats.sortino()).isCloseTo(11.22, within(1e-9));
        // 年化 = (1+0.08)^(365.25/2)-1（两日窗口），calmar = 年化 / |max_dd|
        double annualExpected = Math.pow(1.08, 365.25 / 2.0) - 1;
        assertThat(stats.annualReturn()).isCloseTo(annualExpected, within(1e-2));
        assertThat(stats.calmar()).isCloseTo(annualExpected / 0.1, within(1e-2));
        assertThat(stats.medianPnl()).isCloseTo(0.05, within(1e-12));
        assertThat(stats.avgHoldingDays()).isCloseTo(1.5, within(1e-9));
        assertThat(stats.nTrades()).isEqualTo(2L);
        // 空 trades → total_return 0 / n_trades 0
        SimStats empty = BacktestEngine.calcStats(List.of(), 1_000_000.0, D0, D0, false);
        assertThat(empty.totalReturn()).isCloseTo(0.0, within(1e-12));
        assertThat(empty.nTrades()).isEqualTo(0L);
    }

    // ── open_t 建仓口径（2f27d5394） ───────────────────────────────── */

    @Test
    void openTEntryFillsAtSignalDayOpen() {
        // 同一信号日 open=9.5 / close=13.5 / 次日 open=14.0：open_t=9.5（信号当日
        // 开盘，竞价/开盘前信号专用）、close_t=13.5（对照）；open_t+1=14.0 另有
        // 既有用例覆盖（上游 test_limit_up_close_fill.py 同景）
        BacktestPanel.Builder builder = BacktestPanel.builder();
        builder.addRow("A.SZ", D0, 9.5, 13.0, 9.4, 13.5, 1000.0, 1.0, "甲",
                false, false, true, false);
        builder.addRow("A.SZ", D1, 14.0, 14.2, 13.8, 14.0, 1000.0, 1.0, "甲",
                false, false, false, true);
        builder.addRow("A.SZ", D2, 13.0, 13.2, 12.8, 13.0, 1000.0, 1.0, "甲",
                false, false, false, false);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        MatcherConfig openT = MatcherConfig.builder()
                .feesPct(0.0).slippageBps(0.0)
                .matching(MatcherConfig.FillPolicy.OPEN_T)
                .maxPositions(1).maxExposurePct(1.0)
                .initialCapital(1_000_000.0)
                .build();
        SimResult result = engine.simulateMarketMatrix(matrix, openT, SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(1);
        TradeRecord trade = result.trades().get(0);
        assertThat(trade.entryDate()).isEqualTo(D0);
        assertThat(trade.entryPrice()).isCloseTo(9.5, within(1e-9));
        // 出场档回退到 open_t → 引擎侧隐式按 close_t（当日开盘卖出无意义）
        assertThat(trade.exitDate()).isEqualTo(D1);
        assertThat(trade.exitPrice()).isCloseTo(14.0, within(1e-9));

        // 同面板 close_t 对照：入场必须是收盘 13.5（三口径互异的 open_t/close_t 半边）
        MatcherConfig closeT = MatcherConfig.builder()
                .feesPct(0.0).slippageBps(0.0)
                .matching(MatcherConfig.FillPolicy.CLOSE_T)
                .maxPositions(1).maxExposurePct(1.0)
                .initialCapital(1_000_000.0)
                .build();
        SimResult closeRun = engine.simulateMarketMatrix(matrix, closeT, SimulationOptions.DEFAULT);
        assertThat(closeRun.trades().get(0).entryPrice()).isCloseTo(13.5, within(1e-9));
    }

    @Test
    void openTOneWordLimitUpBlocksBuy() {
        // 一字板（四价一致 + limitUp）开盘即封死 → open_t 买不进（既有
        // onePriceLimit 闸门口径无关，直接复用）
        BacktestPanel.Builder builder = BacktestPanel.builder();
        builder.addRow("A.SZ", D0, 13.0, 13.0, 13.0, 13.0, 1000.0, 1.0, "甲",
                true, false, true, false);
        builder.addRow("A.SZ", D1, 13.5, 13.5, 13.5, 13.5, 1000.0, 1.0, "甲",
                false, false, false, true);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        MatcherConfig openT = MatcherConfig.builder()
                .feesPct(0.0).slippageBps(0.0)
                .matching(MatcherConfig.FillPolicy.OPEN_T)
                .maxPositions(1).maxExposurePct(1.0)
                .initialCapital(1_000_000.0)
                .build();
        SimResult result = engine.simulateMarketMatrix(matrix, openT, SimulationOptions.DEFAULT);
        assertThat(result.trades()).isEmpty();
        assertThat(result.stats().execution()).containsEntry("buy_limit_up", 1L);
    }

    // ── 首笔亏损计入回撤（478ce89c2） ─────────────────────────────── */

    @Test
    void initialLossesCountTowardsIndependentDrawdown() {
        // 峰值锚 1.0 + 逐日增量口径：三笔连 -10% → max_drawdown == total_return
        // == -0.271（修复前由 round 净值反推、峰值锚首日净值 → 首笔亏损整段丢失）
        BacktestPanel.Builder builder = BacktestPanel.builder();
        addBar(builder, D0, 10.0, true, false);
        builder.addRow("A.SZ", D1, 9.0, 9.0, 9.0, 9.0, 1000.0, 1.0, "甲",
                false, false, true, true);
        builder.addRow("A.SZ", D2, 8.1, 8.1, 8.1, 8.1, 1000.0, 1.0, "甲",
                false, false, true, true);
        builder.addRow("A.SZ", D3, 7.29, 7.29, 7.29, 7.29, 1000.0, 1.0, "甲",
                false, false, false, true);
        MarketMatrix matrix = MarketMatrixBuilder.build(builder.build(), 0, 0);
        SimResult result = engine.simulateIndependentMarketMatrix(matrix, 3, zeroCostConfig(),
                SimulationOptions.DEFAULT);
        assertThat(result.trades()).hasSize(3);
        assertThat(result.stats().totalReturn()).isCloseTo(-0.271, within(1e-9));
        assertThat(result.stats().maxDrawdown()).isCloseTo(-0.271, within(1e-9));

        // MC 抽样与逐笔统计同值（pnls 全等 → 每条抽样路径同形，p50 == p95）
        SimResult withMc = engine.simulateIndependentMarketMatrix(matrix, 3, zeroCostConfig(),
                new SimulationOptions(true, false, false, false, false, true));
        assertThat(withMc.stats().mcMaxddP50()).isCloseTo(-0.271, within(1e-9));
        assertThat(withMc.stats().mcMaxddP95()).isCloseTo(withMc.stats().mcMaxddP50(),
                within(1e-9));
    }

    private static TradeRecord trade(double pnlPct, int duration) {
        return new TradeRecord("A.SZ", "", D0, D1, 10.0, 10.0 * (1 + pnlPct), pnlPct,
                duration, "signal", 100.0, 1.0, 0.0, 1000.0, 1000.0 * (1 + pnlPct),
                1000.0 * pnlPct, 0.0, D0, D1, 0, null, null);
    }
}
