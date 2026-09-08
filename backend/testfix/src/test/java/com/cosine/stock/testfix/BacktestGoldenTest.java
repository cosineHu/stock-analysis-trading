package com.cosine.stock.testfix;

import com.cosine.stock.domain.backtest.BacktestEngine;
import com.cosine.stock.domain.backtest.BacktestPanel;
import com.cosine.stock.domain.backtest.MatcherConfig;
import com.cosine.stock.domain.backtest.MarketMatrix;
import com.cosine.stock.domain.backtest.MarketMatrixBuilder;
import com.cosine.stock.domain.backtest.SimResult;
import com.cosine.stock.domain.backtest.SimulationOptions;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * 回测内核 golden 对拍（M4 票01，spec Testing Decisions 接缝一）。
 *
 * <p>同一份合成 fixture（10 标的 × 250 交易日，构造涨停一字/跌停一字挂起/停牌/
 * 当日回买拒绝/open_t+1 vs close_t/费用滑点/风控退出/整手 floor 边界）双跑：
 * TSP Python 引擎（vendored engine.py 两条 matrix-native 生产路径，期望由
 * {@code generate-fixtures.py --backtest-only} 真跑产出）vs 本仓 Java 移植。
 * 对齐严格度 = 净值/回撤曲线 + 全部 stats 逐值 + <b>trades 逐笔</b>
 * （GoldenCompare 相对容差 1e-9、NaN≡null；含蒙卡 p50/p95——Java 侧逐位复刻
 * numpy PCG64 随机流，见 domain {@link com.cosine.stock.domain.backtest.NumpyPcg64}）。
 *
 * <p>两路径口径差异如实保留（expected 以路径实际输出为准）：
 * independent 为候选执行统计（mode=full，样本收益曲线无组合资金语义，无 cash/exposure），
 * portfolio 为账户级统计（净值曲线含 cash/positions/exposure、calmar/final_equity 等）。
 * statistics_ms（计时）与 market_matrix_bytes（numpy 实现相关）双侧剔除，不对拍。
 */
@Execution(ExecutionMode.SAME_THREAD)
final class BacktestGoldenTest {

    BacktestGoldenTest() {
    }

    static Stream<BacktestFixtures.CaseSpec> cases() {
        return BacktestFixtures.cases().stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void goldenMatchesTspPython(BacktestFixtures.CaseSpec spec) {
        BacktestPanel panel = BacktestFixtures.panel();
        // open_t+1 口径的信号右移在矩阵构建期表达（TSP 编排层同款：build_market_matrix delay）
        int entryDelay = "open_t+1".equals(spec.entryFill()) ? 1 : 0;
        int exitDelay = "open_t+1".equals(spec.exitFill()) ? 1 : 0;
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, entryDelay, exitDelay);
        MatcherConfig config = MatcherConfig.builder()
                .matching(policy(spec.matching()))
                .entryFill(policy(spec.entryFill()))
                .exitFill(policy(spec.exitFill()))
                .feesPct(spec.feesPct())
                .commissionPct(spec.commissionPct())
                .stampTaxPct(spec.stampTaxPct())
                .slippageBps(spec.slippageBps())
                .stopLossPct(spec.stopLossPct())
                .takeProfitPct(spec.takeProfitPct())
                .trailingStopPct(spec.trailingStopPct())
                .trailingTakeProfit(spec.ttpActivatePct(), spec.ttpDrawdownPct())
                .maxHoldDays(spec.maxHoldDays())
                .maxPositions(spec.maxPositions())
                .maxExposurePct(spec.maxExposurePct())
                .scoreMin(spec.scoreMin())
                .scoreMax(spec.scoreMax())
                .initialCapital(spec.initialCapital())
                .positionSizing(sizing(spec.positionSizing()))
                .build();

        BacktestEngine engine = new BacktestEngine();
        SimResult result = "portfolio".equals(spec.path())
                ? engine.simulateMarketMatrix(matrix, config, SimulationOptions.DEFAULT)
                : engine.simulateIndependentMarketMatrix(
                        matrix, spec.rawCandidates(), config, SimulationOptions.DEFAULT);

        GoldenCompare.assertMatches(
                BacktestFixtures.expectedTrades(spec.caseId()),
                BacktestFixtures.actualTrades(result));
        GoldenCompare.assertMatches(
                BacktestFixtures.expectedEquityCurve(spec.caseId()),
                BacktestFixtures.actualEquityCurve(result));
        GoldenCompare.assertMatches(
                BacktestFixtures.expectedDrawdown(spec.caseId()),
                BacktestFixtures.actualDrawdown(result));
        GoldenCompare.assertMatches(
                BacktestFixtures.expectedPerSymbol(spec.caseId()),
                BacktestFixtures.actualPerSymbol(result));
        GoldenCompare.assertMatches(
                BacktestFixtures.expectedStats(spec.caseId(), spec.path()),
                BacktestFixtures.actualStats(result, spec.path()));
    }

    private static MatcherConfig.FillPolicy policy(String value) {
        return "open_t+1".equals(value)
                ? MatcherConfig.FillPolicy.OPEN_T_PLUS_1 : MatcherConfig.FillPolicy.CLOSE_T;
    }

    private static MatcherConfig.PositionSizing sizing(String value) {
        return "score_weight".equals(value)
                ? MatcherConfig.PositionSizing.SCORE_WEIGHT : MatcherConfig.PositionSizing.EQUAL;
    }
}
