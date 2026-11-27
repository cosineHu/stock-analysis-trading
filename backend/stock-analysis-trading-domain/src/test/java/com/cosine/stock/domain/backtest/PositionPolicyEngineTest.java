package com.cosine.stock.domain.backtest;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * 策略化仓位（M152，上游 position_policies + _apply_position_policy 移植）：
 * normalize_result 强校验（fail-closed）三面、builtin vol_target/drawdown 模板
 * 公式 golden、引擎接线（权重进资金分配、budget_scale 只缩预算、compute 抛错
 * 当日回退等权并计数 position_policy_fallback）。
 *
 * <p>引擎面金额注意两处钳制：allocation = min(totalBudget×weight, targetValue)
 * （单仓上限 targetValue = equity×exposure/maxPositions 恒在 budget/n 量级，权重
 * &gt;1/n 即触钳）+ 100 股整手 floor——期望值按此推导。
 */
class PositionPolicyEngineTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);

    private final BacktestEngine engine = new BacktestEngine();

    // ── normalize_result 强校验（fail-closed，中文报错面向用户） ── */

    private static PositionPolicyContract.PositionSizingResult result(List<Double> weights,
                                                                      double scale) {
        return new PositionPolicyContract.PositionSizingResult(weights, scale);
    }

    /** compute 调用解包（契约方法声明 throws Exception；测试用例不 catch）。 */
    private static PositionPolicyContract.PositionSizingResult silent(
            PositionPolicyContract.ComputeFn compute,
            PositionPolicyContract.PositionSizingContext ctx) {
        try {
            return compute.compute(ctx);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void normalizeValidatesLengthFinitenessSumAndScale() {
        var ok = PositionPolicyContract.normalizeResult(result(List.of(2.0, 6.0), 0.5), 2);
        assertThat(ok.weights()).containsExactly(0.25, 0.75);
        assertThat(ok.budgetScale()).isEqualTo(0.5);
        // 长度不等于候选数
        assertThatThrownBy(() -> PositionPolicyContract.normalizeResult(
                result(List.of(1.0), 1.0), 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("候选数 2");
        // 非有限值
        assertThatThrownBy(() -> PositionPolicyContract.normalizeResult(
                result(List.of(1.0, Double.NaN), 1.0), 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是有限值");
        // 和 ≤ 0
        assertThatThrownBy(() -> PositionPolicyContract.normalizeResult(
                result(List.of(0.0, 0.0), 1.0), 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("必须大于 0");
        // budget_scale ≤ 0 非法；>1 钳制到 1
        assertThatThrownBy(() -> PositionPolicyContract.normalizeResult(
                result(List.of(1.0, 1.0), 0.0), 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("budget_scale");
        assertThat(PositionPolicyContract.normalizeResult(result(List.of(1.0, 1.0), 3.0), 2)
                .budgetScale()).isEqualTo(1.0);
    }

    @Test
    void normalizeClampsNegativeWeightsThenRenormalizes() {
        // 负权重归零后再归一（上游 normalize_result 同式）
        var out = PositionPolicyContract.normalizeResult(result(List.of(-1.0, 2.0, 2.0), 1.0), 3);
        assertThat(out.weights()).containsExactly(0.0, 0.5, 0.5);
        // 全负 + 合计 ≤ 0：先命中「和必须大于 0」（上游校验同序——去负分支只在
        // 总和为正时可达，纯属防御）
        assertThatThrownBy(() -> PositionPolicyContract.normalizeResult(
                result(List.of(-1.0, 0.0), 1.0), 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("和必须大于 0");
    }

    // ── builtin 模板公式 golden ─────────────────────────────────── */

    @Test
    void volTargetWeightsByInversePopulationVolatility() {
        // 收益序列固定：A 波动大、B 波动小（np.std = 总体标准差 ddof=0）→ B 权重更大
        Map<String, List<Double>> returns = new HashMap<>();
        returns.put("A", new ArrayList<>(List.of(0.0, 0.1, -0.1, 0.1, -0.1, 0.1)));
        returns.put("B", new ArrayList<>(List.of(0.01, 0.02, 0.01, 0.02, 0.01, 0.02)));
        var ctx = new PositionPolicyContract.PositionSizingContext(
                List.of(new PositionPolicyContract.Candidate("A", 1.0),
                        new PositionPolicyContract.Candidate("B", 0.5)),
                returns, List.of(),
                new PositionPolicyContract.PortfolioState(0, 100_000, 0, 0),
                Map.of("window", 20));
        var compute = BuiltinPositionPolicies.resolve("vol_target", Map.of());
        var normalized = PositionPolicyContract.normalizeResult(silent(compute, ctx), 2);
        double meanA = 0.1 / 6.0;
        double stdA = 0.0;
        for (double v : new double[] {0.0, 0.1, -0.1, 0.1, -0.1, 0.1}) {
            stdA += Math.pow(v - meanA, 2);
        }
        stdA = Math.sqrt(stdA / 6.0);
        double invA = 1.0 / Math.max(stdA, 1e-6);
        double invB = 1.0 / 0.005;   // B 总体 std = 0.005
        assertThat(normalized.weights()[0]).isCloseTo(invA / (invA + invB), within(1e-12));
        assertThat(normalized.weights()[1]).isCloseTo(invB / (invA + invB), within(1e-12));
        assertThat(normalized.budgetScale()).isEqualTo(1.0);
        // 样本不足 5 → 2% 兜底波动率（上游 compute 同式）
        var shortCtx = new PositionPolicyContract.PositionSizingContext(
                List.of(new PositionPolicyContract.Candidate("A", 1.0)),
                Map.of("A", List.of(0.1, 0.2)), List.of(),
                new PositionPolicyContract.PortfolioState(0, 100_000, 0, 0), Map.of());
        assertThat(PositionPolicyContract.normalizeResult(silent(compute, shortCtx), 1)
                .weights()[0]).isCloseTo(1.0, within(1e-12));
    }

    @Test
    void drawdownScalesBudgetByPortfolioDrawdown() {
        // drawdown=-0.05、容忍 20% → scale = max(0.3, 1 − 0.05/0.2) = 0.75；等权
        var ctx = new PositionPolicyContract.PositionSizingContext(
                List.of(new PositionPolicyContract.Candidate("A", 1.0),
                        new PositionPolicyContract.Candidate("B", 0.5)),
                Map.of(), List.of(),
                new PositionPolicyContract.PortfolioState(0, 100_000, -0.05, 2),
                Map.of("max_drawdown", 20.0, "floor_scale", 0.3));
        var compute = BuiltinPositionPolicies.resolve("drawdown", Map.of());
        var normalized = PositionPolicyContract.normalizeResult(silent(compute, ctx), 2);
        assertThat(normalized.budgetScale()).isCloseTo(0.75, within(1e-12));
        assertThat(normalized.weights()).containsExactly(0.5, 0.5);
        // 回撤超过容忍值 → 触底 floor_scale
        var deepCtx = new PositionPolicyContract.PositionSizingContext(
                List.of(new PositionPolicyContract.Candidate("A", 1.0)), Map.of(), List.of(),
                new PositionPolicyContract.PortfolioState(0, 100_000, -0.5, 0),
                Map.of("max_drawdown", 20.0, "floor_scale", 0.3));
        assertThat(PositionPolicyContract.normalizeResult(silent(compute, deepCtx), 1)
                .budgetScale()).isCloseTo(0.3, within(1e-12));
    }

    @Test
    void unknownPolicyIdReturnsNull() {
        assertThat(BuiltinPositionPolicies.resolve("nope", Map.of())).isNull();
        assertThat(BuiltinPositionPolicies.resolve("vol_target", null)).isNotNull();
    }

    // ── 引擎接线：权重进资金分配、budget_scale 缩预算、异常兜底计数 ── */

    /**
     * 两标的七日面板：D0-D4 预热、D5 双双入场信号（收益窗 [0..5] 恰 5 个日收益，
     * 越过 vol_target 的 5 样本门槛）、D6 出场。A 慢牛（波动极小）、B 高波动
     * （±4% 锯齿）；score 同值按 asset 升序稳定入选。
     */
    private static MarketMatrix twoAssetPanel() {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        String[] symbols = {"A.SZ", "B.SZ"};
        for (String symbol : symbols) {
            for (int i = 0; i < 7; i++) {
                boolean entry = i == 5;
                boolean exit = i == 6;
                double close = "A.SZ".equals(symbol)
                        ? 10.0 + i * 0.01
                        : (i % 2 == 0 ? 10.4 : 9.6);
                builder.addRow(symbol, D0.plusDays(i), close, close * 1.01, close * 0.99, close,
                        1_000_000.0, 1.0, symbol, false, false, entry, exit, 1.0);
            }
        }
        return MarketMatrixBuilder.build(builder.build(), 0, 0);
    }

    private static MatcherConfig policyConfig(PositionPolicyContract.ComputeFn compute) {
        return MatcherConfig.builder()
                .matching(MatcherConfig.FillPolicy.CLOSE_T)
                .positionSizing(MatcherConfig.PositionSizing.POLICY)
                .positionPolicyCompute(compute)
                .feesPct(0.0).slippageBps(0.0)
                .maxPositions(2).maxExposurePct(1.0)
                .initialCapital(100_000.0)
                .build();
    }

    @Test
    void engineAppliesWeightsAndBudgetScale() {
        // 权重 [0.75, 0.25]：A 触单仓钳（targetValue=50k → 4900 股 ×10.05 = 49245），
        // B = 25000/9.6 = 2600 股 → 24960；budget_scale=0.5 → 总预算缩半
        //（B 精确减半 12480；A 脱钳改按权重 37500 → 3700 股 ×10.05 = 37185）
        MarketMatrix matrix = twoAssetPanel();
        SimResult base = engine.simulateMarketMatrix(matrix,
                policyConfig(ctx -> new PositionPolicyContract.PositionSizingResult(
                        List.of(0.75, 0.25), 1.0)),
                SimulationOptions.DEFAULT, null, null, null);
        assertThat(base.trades()).hasSize(2);
        double entryA = base.trades().get(0).entryValue();
        double entryB = base.trades().get(1).entryValue();
        assertThat(entryA).isCloseTo(49_245.0, within(1e-6));
        assertThat(entryB).isCloseTo(24_960.0, within(1e-6));

        SimResult scaled = engine.simulateMarketMatrix(matrix,
                policyConfig(ctx -> new PositionPolicyContract.PositionSizingResult(
                        List.of(0.75, 0.25), 0.5)),
                SimulationOptions.DEFAULT, null, null, null);
        assertThat(scaled.trades().get(0).entryValue()).isCloseTo(37_185.0, within(1e-6));
        assertThat(scaled.trades().get(1).entryValue())
                .isCloseTo(entryB / 2, within(1e-6));
        assertThat(scaled.trades().get(0).entryValue()).isLessThan(entryA);
    }

    @Test
    void engineFallsBackToEqualWeightsOnBrokenCompute() {
        MarketMatrix matrix = twoAssetPanel();
        // compute 抛错 → 当日回退等权（A 触单仓钳：4900 股 ×10.05 = 49245；
        // B = 50000/9.6 = 5200 股 → 49920）+ 兜底计数
        SimResult boom = engine.simulateMarketMatrix(matrix,
                policyConfig(ctx -> {
                    throw new IllegalStateException("boom");
                }),
                SimulationOptions.DEFAULT, null, null, null);
        assertThat(boom.trades()).hasSize(2);
        assertThat(boom.trades().get(0).entryValue()).isCloseTo(49_245.0, within(1e-6));
        assertThat(boom.trades().get(1).entryValue()).isCloseTo(49_920.0, within(1e-6));
        assertThat(boom.stats().execution().get("position_policy_fallback")).isEqualTo(1L);
        // 输出非法（长度不匹配）同样兜底
        SimResult badShape = engine.simulateMarketMatrix(matrix,
                policyConfig(ctx -> new PositionPolicyContract.PositionSizingResult(
                        List.of(1.0), 1.0)),
                SimulationOptions.DEFAULT, null, null, null);
        assertThat(badShape.stats().execution().get("position_policy_fallback")).isEqualTo(1L);
    }

    @Test
    void engineVolTargetDropsHighVolCandidateBelowOneLot() {
        // builtin vol_target：A 波动极小 → 权重≈全部预算（触单仓钳 50k）；
        // B 高波动 → 分配 1.87 元低于一手（~960 元）→ buy_lot_size 拒入
        MarketMatrix matrix = twoAssetPanel();
        SimResult result = engine.simulateMarketMatrix(matrix,
                policyConfig(BuiltinPositionPolicies.resolve("vol_target", Map.of())),
                SimulationOptions.DEFAULT, null, null, null);
        assertThat(result.trades()).hasSize(1);
        assertThat(result.trades().get(0).symbol()).isEqualTo("A.SZ");
        assertThat(result.trades().get(0).entryValue()).isCloseTo(49_245.0, within(1e-6));
        assertThat(result.stats().execution()
                .getOrDefault("position_policy_fallback", 0L)).isEqualTo(0L);
    }
}
