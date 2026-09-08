package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 注册跟踪增量口径一致性（票 M4-09 验收：首注册历史回补与一次性回测口径一致，
 * 同区间分段对拍）。
 *
 * <p>口径 = 工单裁量结论：跟踪增量取「<b>每次全区间重跑 + 只落当日点</b>」
 * （引擎无断点续跑面，逐日独立跑无法保持持仓连续性），配合
 * {@link SimulationOptions}<b>{@code liquidateAtEnd=false}</b>（本仓新增开关，
 * 消除末日强平费对当日点的污染）。对拍面：
 * <ol>
 *   <li><b>主断言</b>：逐日分段重跑（range [start, D_i]，liquidateAtEnd=false，
 *       末段取曲线尾点）拼接的净值曲线 ≡ 同区间一次性全区间回测
 *       （range [start, end]，liquidateAtEnd=false）逐点全键相等——
 *       date/value/cash/positions/exposure 逐值严格相等；</li>
 *   <li><b>默认口径回归</b>：liquidateAtEnd=true（移植语义/TSP 报表口径）的一次性
 *       全区间曲线与跟踪曲线在<b>全部 interior 点</b>相等（末日强平只影响区间
 *       末点——声明性偏差）；</li>
 *   <li><b>持仓一致</b>：分段末次重跑的 openPositions ≡ 一次性（liquidateAtEnd=
 *       false）的 openPositions（逐字段）；区间内零信号段两者均为空曲线——
 *       跟踪侧落 initialCapital 平点，与一次性曲线的 pre-entry 点同值。</li>
 * </ol>
 */
class TrackIncrementalConsistencyTest {

    /** 16 个交易日（2025-08 全月工作日，含多次金叉/死叉往返）。 */
    private static final List<LocalDate> DAYS = tradingDays(LocalDate.of(2025, 8, 1), 16);

    private static StrategyBacktestService.PanelData data;

    @BeforeAll
    static void load() {
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        // A.SZ：D3 金叉入场 → D7 死叉出场 → D10 金叉再入场 → D14 死叉出场
        bars.put("A.SZ", series("A.SZ", new double[][] {
                // {close, ma5, ma20, ma60, vol_ratio}
                {10.00, 9.80, 10.10, 10.00, 1.0},
                {10.10, 9.95, 10.08, 10.00, 1.0},
                {10.50, 10.20, 10.05, 10.00, 2.0},   // D3 金叉 + 量比 + MA60 上方 → 入场
                {10.60, 10.40, 10.06, 10.00, 1.0},
                {10.70, 10.60, 10.08, 10.00, 1.0},
                {10.65, 10.65, 10.10, 10.00, 1.0},
                {10.30, 10.05, 10.15, 10.00, 1.0},   // D7 死叉 → 出场
                {10.10, 10.00, 10.22, 10.00, 1.0},
                {10.20, 10.20, 10.30, 10.00, 1.5},
                {10.80, 10.50, 10.24, 10.00, 2.2},   // D10 金叉 → 再入场
                {10.90, 10.70, 10.26, 10.00, 1.0},
                {11.00, 10.90, 10.30, 10.00, 1.0},
                {10.95, 10.95, 10.35, 10.00, 1.0},
                {10.50, 10.30, 10.40, 10.00, 1.0},   // D14 死叉 → 出场
                {10.40, 10.20, 10.42, 10.00, 1.0},
                {10.45, 10.30, 10.44, 10.00, 1.0}}));
        // B.SZ：错后/错落两日的同构往返（与 A 组合持仓重叠/接力）
        bars.put("B.SZ", series("B.SZ", new double[][] {
                {20.00, 19.70, 20.10, 20.00, 1.0},
                {20.10, 19.85, 20.08, 20.00, 1.0},
                {20.05, 19.95, 20.06, 20.00, 1.0},
                {20.60, 20.20, 20.04, 20.00, 2.0},   // D4 金叉 → 入场
                {20.70, 20.40, 20.06, 20.00, 1.0},
                {20.75, 20.60, 20.08, 20.00, 1.0},
                {20.80, 20.70, 20.10, 20.00, 1.0},
                {20.40, 20.05, 20.15, 20.00, 1.0},   // D8 死叉 → 出场
                {20.20, 20.10, 20.18, 20.00, 1.0},
                {20.30, 20.15, 20.20, 20.00, 1.4},
                {20.90, 20.60, 20.22, 20.00, 2.1},   // D11 金叉 → 入场
                {21.00, 20.80, 20.26, 20.00, 1.0},
                {21.05, 20.95, 20.30, 20.00, 1.0},
                {20.60, 20.85, 20.36, 20.00, 1.0},
                {20.50, 20.30, 20.38, 20.00, 1.0},   // D15 死叉 → 出场
                {20.55, 20.20, 20.40, 20.00, 1.0}}));
        // C.SZ：D13 金叉入场后持至区间末（末日在场持仓 → 默认口径 end 强平面）
        bars.put("C.SZ", series("C.SZ", new double[][] {
                {5.00, 4.90, 5.10, 5.00, 1.0},
                {5.00, 4.95, 5.10, 5.00, 1.0},
                {5.05, 5.00, 5.10, 5.00, 1.0},
                {5.05, 5.02, 5.10, 5.00, 1.0},
                {5.05, 5.04, 5.10, 5.00, 1.0},
                {5.05, 5.05, 5.10, 5.00, 1.0},
                {5.05, 5.06, 5.10, 5.00, 1.0},
                {5.00, 5.05, 5.10, 5.00, 1.0},
                {5.00, 5.03, 5.10, 5.00, 1.0},
                {5.05, 5.02, 5.10, 5.00, 1.0},
                {5.10, 5.04, 5.10, 5.00, 1.0},
                {5.10, 5.06, 5.10, 5.00, 1.0},
                {5.30, 5.20, 5.10, 5.00, 2.0},   // D13 金叉 → 入场（持至末日）
                {5.30, 5.25, 5.10, 5.00, 1.0},
                {5.35, 5.30, 5.10, 5.00, 1.0},
                {5.40, 5.35, 5.10, 5.00, 1.0}}));
        data = new StrategyBacktestService.PanelData(bars,
                Map.of("A.SZ", "甲", "B.SZ", "乙", "C.SZ", "丙"));
    }

    /** 显式注入指标值的合成序列（StrategyBacktestServiceTest 同款构造）。 */
    private static List<StrategyBar> series(String symbol, double[][] rows) {
        List<StrategyBar> bars = new ArrayList<>();
        for (int i = 0; i < rows.length; i++) {
            LocalDate date = DAYS.get(i);
            double close = rows[i][0];
            EnrichedRow row = new EnrichedRow(symbol, date, close * 0.995, close * 1.01,
                    close * 0.99, close, 1_000_000.0, null, close, close * 1.01,
                    close * 0.99, null, 0, 0, null);
            TrendBasicIndicators trend = new TrendBasicIndicators(
                    rows[i][1], null, rows[i][2], null, rows[i][3], null, rows[i][4], null);
            bars.add(new StrategyBar(row, trend, null, null));
        }
        return bars;
    }

    private static List<LocalDate> tradingDays(LocalDate first, int count) {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = first;
        while (days.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    private static SimResult run(StrategyBacktestService.Range range, boolean liquidateAtEnd) {
        return StrategyBacktestService.run(
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(data)
                        .registry(StrategyRegistry.withBuiltinDefaults())
                        .entryStrategies("ma_golden_cross")
                        .exitStrategies("ma_golden_cross")
                        .range(range)
                        .matcher(MatcherConfig.defaults())
                        .options(new SimulationOptions(false, true, true, false, false,
                                liquidateAtEnd))
                        .build());
    }

    @Test
    void incrementalRerunCurveEqualsOneShotContinuousRun() {
        LocalDate start = DAYS.get(0);
        LocalDate end = DAYS.get(DAYS.size() - 1);

        SimResult oneShot = run(new StrategyBacktestService.Range(start, end), false);
        assertThat(oneShot.equityCurve()).hasSize(DAYS.size());
        assertThat(oneShot.trades()).isNotEmpty();   // 对拍有效性：区间内确有往返

        // 逐日分段重跑（工单「其后每日追加一日」形态）：每次 [start, D_i] 全区间重跑，
        // 取当日点；曲线空（区间内零信号）落 initialCapital 平点（TrackRunExe 同语义）
        List<SimResult.EquityPoint> incremental = new ArrayList<>();
        List<SimResult.OpenPosition> finalOpenPositions = List.of();
        for (LocalDate day : DAYS) {
            SimResult segment = run(new StrategyBacktestService.Range(start, day), false);
            if (segment.equityCurve().isEmpty()) {
                double initial = MatcherConfig.defaults().initialCapital();
                incremental.add(new SimResult.EquityPoint(day.toString(), initial,
                        initial, 0, 0.0));
            } else {
                SimResult.EquityPoint last =
                        segment.equityCurve().get(segment.equityCurve().size() - 1);
                incremental.add(last);
                if (day.equals(end)) {
                    finalOpenPositions = segment.openPositions();
                }
            }
        }

        // 主断言：分段累加曲线 ≡ 一次性全区间曲线（逐点逐键严格相等）
        assertThat(incremental).hasSameSizeAs(oneShot.equityCurve());
        for (int i = 0; i < incremental.size(); i++) {
            SimResult.EquityPoint expected = oneShot.equityCurve().get(i);
            SimResult.EquityPoint actual = incremental.get(i);
            assertThat(actual.date()).isEqualTo(expected.date());
            assertThat(actual.value()).as("value@%s", expected.date()).isEqualTo(expected.value());
            assertThat(actual.cash()).as("cash@%s", expected.date()).isEqualTo(expected.cash());
            assertThat(actual.positions()).as("positions@%s", expected.date())
                    .isEqualTo(expected.positions());
            assertThat(actual.exposure()).as("exposure@%s", expected.date())
                    .isEqualTo(expected.exposure());
        }
        // 持仓一致：分段末次重跑 ≡ 一次性连续持仓（逐字段）
        assertThat(finalOpenPositions).containsExactlyElementsOf(oneShot.openPositions());
    }

    @Test
    void interiorPointsMatchDefaultLiquidatingBacktest() {
        LocalDate start = DAYS.get(0);
        LocalDate end = DAYS.get(DAYS.size() - 1);

        SimResult oneShotTracking = run(new StrategyBacktestService.Range(start, end), false);
        SimResult oneShotDefault = run(new StrategyBacktestService.Range(start, end), true);

        // interior 点与默认报表口径（末日强平）逐点相等——跟踪曲线 = 用户回测曲线
        // 去掉「末日强平」这一报表副作用（声明性偏差只在末点）
        int interior = oneShotDefault.equityCurve().size() - 1;
        for (int i = 0; i < interior; i++) {
            SimResult.EquityPoint expected = oneShotDefault.equityCurve().get(i);
            SimResult.EquityPoint actual = oneShotTracking.equityCurve().get(i);
            assertThat(actual.date()).isEqualTo(expected.date());
            assertThat(actual.value()).as("value@%s", expected.date()).isEqualTo(expected.value());
            assertThat(actual.cash()).as("cash@%s", expected.date()).isEqualTo(expected.cash());
            assertThat(actual.positions()).as("positions@%s", expected.date())
                    .isEqualTo(expected.positions());
        }
        // 末点：liquidateAtEnd=false 不产生 end 强平逐笔（跟踪无报表清仓记账）
        assertThat(oneShotDefault.trades())
                .anySatisfy(trade -> assertThat(trade.exitReason()).isEqualTo("end"));
        assertThat(oneShotTracking.trades())
                .noneSatisfy(trade -> assertThat(trade.exitReason()).isEqualTo("end"));
    }
}
