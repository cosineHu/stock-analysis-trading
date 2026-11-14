package com.cosine.stock.domain.factor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * DSL 编译器/求值器单测（票 M4-05）：25 算子逐一已知输入→已知输出（手算基准，
 * 自合成 3 symbol × 6 日面板，含 NaN/常数序列/递增递减形态）+ 窗口纪律编译期
 * 拦截 + 守卫语义（安全除/Kleene/if_else null 条件落 else/winsorize 默认 k）+
 * 动态注册位。与 TSP dsl.py 的逐值/错误码对拍由 testfix golden 承担
 * （FactorDslGoldenTest），本类锁定实现不变量。
 *
 * <p>面板行序 = symbol 段（段内 6 行 = d0..d5）：A 行 0–5（close 10..15 递增、
 * volume 100..150）；B 行 6–11（close 100..50 递减、volume 恒 200）；C 行 12–17
 * （close/volume = 10/300 常数，<b>d1 双 NaN</b>）。
 */
class FactorDslTest {

    static FactorRegistry registry;
    static FactorMatrix panel;
    static List<String> symbols;
    static List<LocalDate> dates;

    @BeforeAll
    static void setUp() {
        registry = FactorRegistry.withBuiltinDefaults();
        symbols = new ArrayList<>();
        dates = new ArrayList<>();
        double[] close = new double[18];
        double[] volume = new double[18];
        Arrays.fill(close, Double.NaN);
        Arrays.fill(volume, Double.NaN);
        int i = 0;
        for (String symbol : List.of("A", "B", "C")) {
            for (int d = 0; d < 6; d++) {
                symbols.add(symbol);
                dates.add(LocalDate.of(2026, 1, d + 1));
                switch (symbol) {
                    case "A" -> {
                        close[i] = 10 + d;
                        volume[i] = 100 + d * 10;
                    }
                    case "B" -> {
                        close[i] = 100 - d * 10;
                        volume[i] = 200;
                    }
                    default -> {
                        if (d != 1) {
                            close[i] = 10;
                            volume[i] = 300;
                        }
                    }
                }
                i++;
            }
        }
        panel = FactorMatrix.of(symbols, dates, Map.of("close", close, "volume", volume));
    }

    private static double[] eval(String formula) {
        CompiledFormula compiled = FactorDsl.compile(formula, registry);
        assertThat(compiled.ok()).as("编译: %s (%s)", formula, compiled.errors()).isTrue();
        double[] values = compiled.expression().eval(panel);
        assertThat(values).as("依赖列齐备: %s", formula).isNotNull();
        return values;
    }

    private static void assertValues(String formula, double[] expected) {
        double[] actual = eval(formula);
        assertThat(actual).hasSize(expected.length);
        for (int i = 0; i < expected.length; i++) {
            if (Double.isNaN(expected[i])) {
                assertThat(actual[i])
                        .as("%s [%d] 应为 NaN(≡null), 实际 %s", formula, i, actual[i])
                        .isNaN();
            } else {
                assertThat(actual[i])
                        .as("%s [%d]", formula, i)
                        .isCloseTo(expected[i], within(1e-12));
            }
        }
    }

    /** A 段（行 0–5，close 10..15 递增，无 NaN）。 */
    private static double[] segA(double v0, double v1, double v2, double v3, double v4, double v5) {
        return new double[]{v0, v1, v2, v3, v4, v5};
    }

    /** C 段（行 12–17，常数 10；<b>d1 = NaN</b>，滚动窗口含 d1 的行全为 NaN）。 */
    private static double[] segC(double v0, double v1, double v2, double v3, double v4, double v5) {
        return new double[]{v0, v1, v2, v3, v4, v5};
    }

    // ------------------------------------------------------------- 时序算子族

    @Nested
    class TimeSeriesOperators {

        @Test
        void tsDelay() {
            assertValues("ts_delay(close, 1)",
                    join(segA(Double.NaN, 10, 11, 12, 13, 14),
                            segA(Double.NaN, 100, 90, 80, 70, 60),
                            segC(Double.NaN, 10, Double.NaN, 10, 10, 10)));
        }

        @Test
        void tsMeanMinSamples() {
            assertValues("ts_mean(close, 2)",
                    join(segA(Double.NaN, 10.5, 11.5, 12.5, 13.5, 14.5),
                            segA(Double.NaN, 95, 85, 75, 65, 55),
                            segC(Double.NaN, Double.NaN, Double.NaN, 10, 10, 10)));
        }

        @Test
        void tsSum() {
            assertValues("ts_sum(close, 3)",
                    join(segA(Double.NaN, Double.NaN, 33, 36, 39, 42),
                            segA(Double.NaN, Double.NaN, 270, 240, 210, 180),
                            segC(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 30, 30)));
        }

        @Test
        void tsMax() {
            assertValues("ts_max(close, 3)",
                    join(segA(Double.NaN, Double.NaN, 12, 13, 14, 15),
                            segA(Double.NaN, Double.NaN, 100, 90, 80, 70),
                            segC(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 10, 10)));
        }

        @Test
        void tsMin() {
            assertValues("ts_min(close, 3)",
                    join(segA(Double.NaN, Double.NaN, 10, 11, 12, 13),
                            segA(Double.NaN, Double.NaN, 80, 70, 60, 50),
                            segC(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 10, 10)));
        }

        @Test
        void tsDelta() {
            assertValues("ts_delta(close, 2)",
                    join(segA(Double.NaN, Double.NaN, 2, 2, 2, 2),
                            segA(Double.NaN, Double.NaN, -20, -20, -20, -20),
                            segC(Double.NaN, Double.NaN, 0, Double.NaN, 0, 0)));
            // n=0: x − x = 0（NaN 行保持 null）
            assertValues("ts_delta(close, 0)",
                    join(segA(0, 0, 0, 0, 0, 0),
                            segA(0, 0, 0, 0, 0, 0),
                            segC(0, Double.NaN, 0, 0, 0, 0)));
        }

        @Test
        void tsRankAverageTies() {
            // 窗内末值平均秩（1 基）; A 递增 → 恒 3; B 递减 → 恒 1; C 常数窗并列 → 2
            assertValues("ts_rank(close, 3)",
                    join(segA(Double.NaN, Double.NaN, 3, 3, 3, 3),
                            segA(Double.NaN, Double.NaN, 1, 1, 1, 1),
                            segC(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 2, 2)));
        }

        @Test
        void tsZscoreGuardOnZeroStd() {
            // 窗 [10,11,12]: mean 11, std(ddof=1)=1 → +1; B 递减窗 → −1; C 常数窗 std=0 → null
            assertValues("ts_zscore(close, 3)",
                    join(segA(Double.NaN, Double.NaN, 1, 1, 1, 1),
                            segA(Double.NaN, Double.NaN, -1, -1, -1, -1),
                            nan(6)));
        }

        @Test
        void tsCorrAndCov() {
            // A: close/volume 同步线性 → corr 1, cov(ddof=1)=10; B 量恒 → corr null、cov 0;
            // C: 常数×常数 → corr 零方差 null、cov 0
            assertValues("ts_corr(close, volume, 3)",
                    join(segA(Double.NaN, Double.NaN, 1, 1, 1, 1),
                            nan(6), nan(6)));
            assertValues("ts_cov(close, volume, 3)",
                    join(segA(Double.NaN, Double.NaN, 10, 10, 10, 10),
                            segA(Double.NaN, Double.NaN, 0, 0, 0, 0),
                            segC(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0, 0)));
        }

        @Test
        void tsQuantileNearest() {
            assertValues("ts_quantile(close, 3, 0.5)",
                    join(segA(Double.NaN, Double.NaN, 11, 12, 13, 14),
                            segA(Double.NaN, Double.NaN, 90, 80, 70, 60),
                            segC(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 10, 10)));
        }

        @Test
        void decayLinearWeightsRecent() {
            // (3·x_t + 2·x_{t−1} + 1·x_{t−2}) / 6
            assertValues("decay_linear(close, 3)",
                    join(segA(Double.NaN, Double.NaN, 68 / 6.0, 74 / 6.0, 80 / 6.0, 86 / 6.0),
                            segA(Double.NaN, Double.NaN, 520 / 6.0, 460 / 6.0, 400 / 6.0, 340 / 6.0),
                            segC(Double.NaN, Double.NaN, Double.NaN, Double.NaN, 10, 10)));
        }
    }

    // ------------------------------------------------------------- 截面算子族

    @Nested
    class CrossSectionalOperators {

        @Test
        void rankAverageTiesOverCount() {
            // d0（行 0/6/12）: A10 B100 C10 → 平均秩 [1.5, 3, 1.5] / 非空数 3
            double[] values = eval("rank(close)");
            assertThat(values[0]).isCloseTo(1.5 / 3, within(1e-12));
            assertThat(values[6]).isCloseTo(1.0, within(1e-12));
            assertThat(values[12]).isCloseTo(1.5 / 3, within(1e-12));
            // d1（行 1/7/13）: C NaN → 非空数 2（A 0.5 / B 1.0）, C 保持 null
            assertThat(values[1]).isCloseTo(0.5, within(1e-12));
            assertThat(values[7]).isCloseTo(1.0, within(1e-12));
            assertThat(values[13]).isNaN();
        }

        @Test
        void zscorePerDate() {
            // d0: mean 40, std(ddof=1)=sqrt(2700) → z(A)=-30/std, z(B)=60/std
            double[] values = eval("zscore(close)");
            assertThat(values[0]).isCloseTo(-30 / Math.sqrt(2700), within(1e-12));
            assertThat(values[6]).isCloseTo(60 / Math.sqrt(2700), within(1e-12));
        }

        @Test
        void winsorizeClipsAndDefaultK() {
            // k=1: d0 界 [40∓std] → B(100) 上截, A/C 未触界
            double hi = 40 + Math.sqrt(2700);
            double[] clipped = eval("winsorize(close, 1)");
            assertThat(clipped[0]).isCloseTo(10, within(1e-12));
            assertThat(clipped[6]).isCloseTo(hi, within(1e-12));
            // 上游省略 k 实为 IndexError（port-trace 偏差）: 本实现按注释意图默认 k=3
            double[] defaulted = eval("winsorize(close)");
            double[] k3 = eval("winsorize(close, 3)");
            assertThat(defaulted).containsExactly(k3);
            assertThat(defaulted[6]).isCloseTo(100, within(1e-12));   // k=3 未触界
        }

        @Test
        void nestedCrossEvaluates() {
            // 嵌套截面上游未捕获异常（port-trace 偏差）: 本实现显式嵌套求值
            double[] values = eval("rank(zscore(close))");
            // d0: z(A)=z(C) 并列平均秩 1.5, z(B)=3 → /3
            assertThat(values[0]).isCloseTo(1.5 / 3, within(1e-12));
            assertThat(values[6]).isCloseTo(1.0, within(1e-12));
        }
    }

    // ------------------------------------------------------------- 算术/守卫

    @Nested
    class ArithmeticAndGuards {

        @Test
        void powerClamp() {
            assertValues("power(close, 2)",
                    join(segA(100, 121, 144, 169, 196, 225),
                            segA(10000, 8100, 6400, 4900, 3600, 2500),
                            segC(100, Double.NaN, 100, 100, 100, 100)));
            assertValues("clamp(close, 11, 13)",
                    join(segA(11, 11, 12, 13, 13, 13),
                            segA(13, 13, 13, 13, 13, 13),
                            segC(11, Double.NaN, 11, 11, 11, 11)));
        }

        @Test
        void minMaxHorizontalSkipNull() {
            // 横向 min/max 跳过 null（C d0 close=NaN → 取 volume/100=3）
            assertValues("min(close, volume / 100)",
                    join(segA(1, 1.1, 1.2, 1.3, 1.4, 1.5),
                            segA(2, 2, 2, 2, 2, 2),
                            segC(3, Double.NaN, 3, 3, 3, 3)));
            assertValues("min(close, 11)",
                    join(segA(10, 11, 11, 11, 11, 11),
                            segA(11, 11, 11, 11, 11, 11),
                            segC(10, 11, 10, 10, 10, 10)));
            assertValues("max(close, 12)",
                    join(segA(12, 12, 12, 13, 14, 15),
                            segA(100, 90, 80, 70, 60, 50),
                            segC(12, 12, 12, 12, 12, 12)));
        }

        @Test
        void logSqrtDomainGuards() {
            assertValues("log(close)",
                    join(segA(Math.log(10), Math.log(11), Math.log(12),
                                    Math.log(13), Math.log(14), Math.log(15)),
                            segA(Math.log(100), Math.log(90), Math.log(80),
                                    Math.log(70), Math.log(60), Math.log(50)),
                            segC(Math.log(10), Double.NaN, Math.log(10),
                                    Math.log(10), Math.log(10), Math.log(10))));
            // log(0)/log(负) → null
            assertValues("log(close - 11)",
                    join(segA(Double.NaN, Double.NaN, 0, Math.log(2), Math.log(3), Math.log(4)),
                            segA(Math.log(89), Math.log(79), Math.log(69),
                                    Math.log(59), Math.log(49), Math.log(39)),
                            nan(6)));
            assertValues("sqrt(close - 9)",
                    join(segA(1, Math.sqrt(2), Math.sqrt(3), 2, Math.sqrt(5), Math.sqrt(6)),
                            segA(Math.sqrt(91), 9, Math.sqrt(71), Math.sqrt(61),
                                    Math.sqrt(51), Math.sqrt(41)),
                            segC(1, Double.NaN, 1, 1, 1, 1)));
            // sqrt 负值守卫（A 尾行 close-15=0 → sqrt(0)=0）
            assertValues("sqrt(close - 15)",
                    join(segA(Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0),
                            segA(Math.sqrt(85), Math.sqrt(75), Math.sqrt(65),
                                    Math.sqrt(55), Math.sqrt(45), Math.sqrt(35)),
                            nan(6)));
        }

        @Test
        void absSign() {
            assertValues("abs(ts_delta(close, 1))",
                    join(segA(Double.NaN, 1, 1, 1, 1, 1),
                            segA(Double.NaN, 10, 10, 10, 10, 10),
                            segC(Double.NaN, Double.NaN, Double.NaN, 0, 0, 0)));
            assertValues("sign(ts_delta(close, 1))",
                    join(segA(Double.NaN, 1, 1, 1, 1, 1),
                            segA(Double.NaN, -1, -1, -1, -1, -1),
                            segC(Double.NaN, Double.NaN, Double.NaN, 0, 0, 0)));
        }

        @Test
        void safeDivision() {
            // 静态常量分母 0 → 编译期 E008
            assertThat(codeOf("close / 0")).containsExactly("E008");
            // 动态恒零分母 → 运行期安全除 null（不报 E008）
            assertValues("close / (close - close)", nan(18));
            assertValues("close / (close * 0 + 2)",
                    join(segA(5, 5.5, 6, 6.5, 7, 7.5),
                            segA(50, 45, 40, 35, 30, 25),
                            segC(5, Double.NaN, 5, 5, 5, 5)));
        }

        @Test
        void ifElseNullConditionTakesElse() {
            // C d1 close=NaN → 条件 NaN → Polars when-null 落 otherwise
            double[] values = eval("if_else(close > 5, 1, -1)");
            assertThat(values[13]).isCloseTo(-1, within(1e-12));
            assertValues("if_else(close > 12, 1, 0)",
                    join(segA(0, 0, 0, 1, 1, 1),
                            segA(1, 1, 1, 1, 1, 1),
                            segC(0, 0, 0, 0, 0, 0)));
        }

        @Test
        void kleeneAndOr() {
            // false ∧ null = false（C d0）; NaN ∧ NaN = NaN（C d1）
            assertValues("close > 100 and close / (close - close) > 0",
                    join(segA(0, 0, 0, 0, 0, 0),
                            segA(0, 0, 0, 0, 0, 0),
                            segC(0, Double.NaN, 0, 0, 0, 0)));
            // true ∨ null = true; NaN ∨ NaN = NaN
            assertValues("close > 5 or close / (close - close) > 0",
                    join(segA(1, 1, 1, 1, 1, 1),
                            segA(1, 1, 1, 1, 1, 1),
                            segC(1, Double.NaN, 1, 1, 1, 1)));
            // false ∨ null = null
            assertValues("close > 100 or close / (close - close) > 0", nan(18));
        }

        @Test
        void precedenceAndUnary() {
            assertValues("close + 2 * 3",
                    join(segA(16, 17, 18, 19, 20, 21),
                            segA(106, 96, 86, 76, 66, 56),
                            segC(16, Double.NaN, 16, 16, 16, 16)));
            assertValues("-close",
                    join(segA(-10, -11, -12, -13, -14, -15),
                            segA(-100, -90, -80, -70, -60, -50),
                            segC(-10, Double.NaN, -10, -10, -10, -10)));
            assertValues("(close + volume / 100) / 2",
                    join(segA(5.5, 6.05, 6.6, 7.15, 7.7, 8.25),
                            segA(51, 46, 41, 36, 31, 26),
                            segC(6.5, Double.NaN, 6.5, 6.5, 6.5, 6.5)));
        }

        @Test
        void booleanCastsToFloat() {
            assertValues("close > 11",
                    join(segA(0, 0, 1, 1, 1, 1),
                            segA(1, 1, 1, 1, 1, 1),
                            segC(0, Double.NaN, 0, 0, 0, 0)));
        }

        @Test
        void crossOfTimeSeriesTwoPhase() {
            // 截面←时序两阶段：滚动和不串 symbol（B 价位恒高于 A → 逐日 rank(B)>rank(A)）
            double[] values = eval("rank(ts_sum(close, 2))");
            for (int d = 1; d < 6; d++) {
                assertThat(values[6 + d]).as("day %d", d).isGreaterThan(values[d]);
            }
        }
    }

    // ------------------------------------------------------------- 编译期纪律

    @Nested
    class CompileTimeDiscipline {

        @Test
        void windowDisciplineRejectedAtCompileTime() {
            assertThat(codeOf("ts_delay(close, -1)")).containsExactly("E005");
            assertThat(codeOf("ts_delta(close, -1)")).containsExactly("E005");
            assertThat(codeOf("ts_mean(close, 1)")).containsExactly("E004");
            assertThat(codeOf("ts_mean(close, 513)")).containsExactly("E004");
            assertThat(codeOf("ts_mean(close, 2.5)")).containsExactly("E004");
            assertThat(codeOf("ts_quantile(close, 5, 1.5)")).containsExactly("E004");
            assertThat(codeOf("ts_delay(close, 0)")).containsExactly("E004");
            assertThat(codeOf("ts_delay(close, 513)")).containsExactly("E004");
            assertThat(codeOf("ts_mean(close)")).containsExactly("E003");
            assertThat(codeOf("ts_mean(close, close)")).containsExactly("E003");
            assertThat(codeOf("ts_quantile(close, 5)")).containsExactly("E003");
            assertThat(codeOf("power(close, 5)")).containsExactly("E010");
            assertThat(codeOf("winsorize(close, 9)")).containsExactly("E011");
            assertThat(codeOf("winsorize(close, 0.5)")).containsExactly("E011");
            assertThat(codeOf("clamp(close, 5, 1)")).containsExactly("E003");
        }

        @Test
        void structuralLimits() {
            assertThat(codeOf("clos + 1")).containsExactly("E001");
            assertThat(codeOf("ma5 + close")).containsExactly("E001");   // 未注册指标列 TSP 同语义 E001
            assertThat(codeOf("foo(close)")).containsExactly("E002");
            assertThat(codeOf("1 + 2")).containsExactly("E016");
            assertThat(codeOf("close +")).containsExactly("E014");
            assertThat(codeOf("(close")).containsExactly("E014");
            assertThat(codeOf("close $ 1")).containsExactly("E014");
            assertThat(codeOf("")).containsExactly("E014");
            assertThat(codeOf("ts_mean(rank(close), 5)")).containsExactly("E009");

            String deep = "close";
            for (int i = 0; i < 13; i++) {
                deep = "(" + deep + " + 1)";
            }
            assertThat(codeOf(deep)).containsExactly("E006");

            StringBuilder wide = new StringBuilder("close");
            for (int i = 0; i < 119; i++) {
                wide.append(" + close");
            }
            assertThat(codeOf(wide.toString())).containsExactly("E007");
        }

        @Test
        void dependencyAndWarmupDerivation() {
            CompiledFormula compiled = FactorDsl.compile("rank(-ts_sum(change_pct, 5))", registry);
            assertThat(compiled.ok()).isTrue();
            assertThat(compiled.dependencies()).containsExactly("change_pct");
            assertThat(compiled.referencedFactors()).containsExactly("change_pct");
            assertThat(compiled.warmupBars()).isEqualTo(6);
            assertThat(compiled.crossSectional()).isTrue();

            compiled = FactorDsl.compile("close + ma20_bias", registry);
            assertThat(compiled.ok()).isTrue();
            assertThat(compiled.dependencies()).containsExactlyInAnyOrder("close", "ma20");
            assertThat(compiled.referencedFactors()).containsExactly("ma20_bias");

            compiled = FactorDsl.compile("turnover_z_60d * 2", registry);
            assertThat(compiled.warmupBars()).isEqualTo(61);   // 引用因子预热传递
        }

        @Test
        void evalFailsClosedOnMissingColumn() {
            CompiledFormula compiled = FactorDsl.compile("close * volume", registry);
            assertThat(compiled.ok()).isTrue();
            FactorMatrix withoutVolume = FactorMatrix.of(
                    symbols, dates, Map.of("close", panel.column("close")));
            assertThat(compiled.expression().eval(withoutVolume)).isNull();   // E013 语义
            assertThat(compiled.expression().eval(panel)).isNotNull();
        }
    }

    // ------------------------------------------------------------- 动态注册位

    @Nested
    class DynamicRegistration {

        @Test
        void registerCustomFactorAndUseInDsl() {
            FactorRegistry local = FactorRegistry.withBuiltinDefaults();
            local.register(new FactorSpec("uf_test", "测试因子", "自定义", "close + 1",
                    FactorSpec.Kind.CUSTOM, 1, Set.of("close"), 1, false,
                    FactorSpec.PitSource.NONE, FactorSpec.ALL_ASSETS, true,
                    "none", "none", "stable", "close + 1", FactorSpec.LANG_DSL));
            CompiledFormula compiled = FactorDsl.compile("uf_test * 2", local);
            assertThat(compiled.ok()).isTrue();
            assertThat(compiled.referencedFactors()).containsExactly("uf_test");
            assertThat(compiled.dependencies()).containsExactly("close");

            FactorMatrix matrix = FactorMaterializer.materialize(panel, List.of("uf_test"), local);
            double[] values = compiled.expression().eval(matrix);
            assertThat(values[0]).isCloseTo(22.0, within(1e-12));   // (close 10 + 1) * 2
        }

        @Test
        void duplicateRegistrationRequiresVersionBump() {
            FactorRegistry local = FactorRegistry.withBuiltinDefaults();
            FactorSpec spec = local.get("kdj_kd_diff");
            assertThatThrownBy(() -> local.register(spec))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("已注册");
            local.register(spec.bumped());   // 版本提升覆盖
            assertThat(local.get("kdj_kd_diff").version()).isEqualTo(2);
        }

        @Test
        void builtinCannotBeUnregistered() {
            FactorRegistry local = FactorRegistry.withBuiltinDefaults();
            assertThatThrownBy(() -> local.unregister("momentum_5d"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不可注销");
        }
    }

    // ---------------------------------------------------------------- 辅助

    private static double[] join(double[] a, double[] b, double[] c) {
        double[] out = new double[a.length + b.length + c.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        System.arraycopy(c, 0, out, a.length + b.length, c.length);
        return out;
    }

    private static double[] nan(int n) {
        double[] out = new double[n];
        Arrays.fill(out, Double.NaN);
        return out;
    }

    private static Set<String> codeOf(String formula) {
        CompiledFormula compiled = FactorDsl.compile(formula, registry);
        assertThat(compiled.ok()).as("应编译失败: %s", formula).isFalse();
        Set<String> codes = new TreeSet<>();
        compiled.errors().forEach(e -> codes.add(e.code()));
        return codes;
    }
}
