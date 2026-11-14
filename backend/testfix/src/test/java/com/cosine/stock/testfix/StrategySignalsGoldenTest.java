package com.cosine.stock.testfix;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票06 策略信号 golden 对拍：domain 26 个 builtin 移植
 * （{@code domain/strategy/builtin/*}）vs vendored TSP matrix_native 策略真跑
 * 信号期望（expected/strategies/part.parquet，生成脚本
 * {@code scripts/testfix/generate-fixtures.py --signals-only}）。
 *
 * <p>对拍口径：同一 fixture（票01 enriched 15 列 + 票02/03 计算态指标 22 列 +
 * instruments 名称表）下，TSP 侧 = 引擎运行时镜像（build_market_data_matrix +
 * engine._matrix_field_columns 字段投影 + compute_signals 整段历史逐格布尔）；
 * Java 侧 = 「截至该日的前缀窗口」逐日评估（{@link StrategyWindow} 仅含有效 bar，
 * shift/滚动按有效观测推进——与 TSP valid-bar 语义一致）。每策略 entry/exit
 * 双通道逐标布尔比对，<b>信号集差异必须为 0</b>。
 *
 * <p>评估面：20 标的 × 241 交易日，有效 (symbol,date) 4684 个；默认参数
 * （factor_rank_research 的受控 scoring 组合见 manifest.expected_signals）。
 */
class StrategySignalsGoldenTest {

    /** golden 中 "symbol|date" 集合的通道键。 */
    private static final String ENTRY = "entry";
    private static final String EXIT = "exit";

    static StrategyRegistry registry;
    static Map<String, Map<String, Set<String>>> expected;
    static Map<String, String> names;
    /** symbol → 升序 bar 序列（enriched + 双族指标）。 */
    static Map<String, List<StrategyBar>> barsBySymbol = new TreeMap<>();
    /** date → 升序 symbol 列表（该日有有效 bar 的标的）。 */
    static Map<LocalDate, List<String>> symbolsByDate = new TreeMap<>();

    /** factor_rank_research 的受控参数（与生成脚本 FACTOR_RANK_PARAMS 一致）。 */
    private static final Map<String, Object> FACTOR_RANK_PARAMS = Map.of(
            "entry_score", 70.0,
            "exit_score", 40.0,
            "top_rank", 20,
            "scoring", Map.of("momentum_20d", 0.4, "vol_ratio_5d", 0.3, "change_pct", 0.3),
            "directions", Map.of());

    @BeforeAll
    static void load() {
        registry = StrategyRegistry.withBuiltinDefaults();
        expected = Fixtures.expectedSignals();
        names = Fixtures.instrumentNames();

        GoldenTable enriched = Fixtures.enrichedExpected();
        GoldenTable trend = Fixtures.expectedIndicators();
        GoldenTable osc = Fixtures.expectedOscillatorIndicators();

        Map<String, Map<LocalDate, StrategyBar>> barGrid = new TreeMap<>();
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
            OscillatorVolatilityIndicators o = new OscillatorVolatilityIndicators(
                    optNum(osc.value(key, "macd_dif")), optNum(osc.value(key, "macd_dea")),
                    optNum(osc.value(key, "macd_hist")), optNum(osc.value(key, "rsi_6")),
                    optNum(osc.value(key, "rsi_14")), optNum(osc.value(key, "rsi_24")),
                    optNum(osc.value(key, "boll_upper")), optNum(osc.value(key, "boll_lower")),
                    optNum(osc.value(key, "kdj_k")), optNum(osc.value(key, "kdj_d")),
                    optNum(osc.value(key, "kdj_j")), optNum(osc.value(key, "atr_14")));
            barGrid.computeIfAbsent(symbol, k -> new TreeMap<>())
                    .put(date, new StrategyBar(row, t, o, null));
        }
        for (Map.Entry<String, Map<LocalDate, StrategyBar>> e : barGrid.entrySet()) {
            List<StrategyBar> bars = new ArrayList<>(e.getValue().values());
            barsBySymbol.put(e.getKey(), bars);
            for (int i = 0; i < bars.size(); i++) {
                LocalDate date = bars.get(i).date();
                symbolsByDate.computeIfAbsent(date, k -> new ArrayList<>()).add(e.getKey());
            }
        }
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

    /** Java 侧全量逐日评估：strategy_id → channel → "symbol|date" 集合。 */
    private Map<String, Map<String, Set<String>>> evaluateAllStrategies() {
        Map<String, Map<String, Set<String>>> actual = new TreeMap<>();
        for (String sid : expected.keySet()) {
            actual.put(sid, new TreeMap<>());
            actual.get(sid).put(ENTRY, new TreeSet<>());
            actual.get(sid).put(EXIT, new TreeSet<>());
        }
        Map<String, StrategyParams> defaults = new HashMap<>();
        for (BuiltinStrategy s : registry.all()) {
            if (s.id().equals("factor_rank_research")) {
                defaults.put(s.id(), StrategyParams.of(s.paramsSchema(), FACTOR_RANK_PARAMS));
            } else {
                defaults.put(s.id(), StrategyParams.defaults(s.paramsSchema()));
            }
        }

        for (Map.Entry<LocalDate, List<String>> day : symbolsByDate.entrySet()) {
            LocalDate date = day.getKey();
            List<String> symbols = day.getValue();   // symbol 升序（TreeMap 值序保持）
            List<String> prefixes = new ArrayList<>();
            List<StrategyWindow> windows = new ArrayList<>();
            for (String symbol : symbols) {
                List<StrategyBar> bars = barsBySymbol.get(symbol);
                int end = indexOfDay(bars, date);
                prefixes.add(symbol + "|" + date);
                windows.add(new StrategyWindow(symbol, names.get(symbol),
                        bars.subList(0, end + 1)));
            }
            for (BuiltinStrategy s : registry.all()) {
                if (s instanceof CrossSectionalStrategy cs) {
                    List<StrategySignal> signals = cs.evaluateCrossSection(
                            windows, defaults.get(s.id()));
                    for (int i = 0; i < signals.size(); i++) {
                        record(actual, s.id(), prefixes.get(i), signals.get(i));
                    }
                } else {
                    for (StrategyWindow window : windows) {
                        record(actual, s.id(),
                                window.symbol() + "|" + window.latest().date(),
                                s.evaluate(window, defaults.get(s.id())));
                    }
                }
            }
        }
        return actual;
    }

    private static int indexOfDay(List<StrategyBar> bars, LocalDate date) {
        // bars 升序且日期唯一：尾部线性回扫（窗口尾部命中率高）
        for (int i = bars.size() - 1; i >= 0; i--) {
            if (bars.get(i).date().equals(date)) {
                return i;
            }
        }
        throw new IllegalStateException("date not in bars: " + date);
    }

    private static void record(Map<String, Map<String, Set<String>>> actual,
                               String sid, String key, StrategySignal signal) {
        if (signal.hit()) {
            actual.get(sid).get(ENTRY).add(key);
        }
        if (signal.exit()) {
            actual.get(sid).get(EXIT).add(key);
        }
    }

    @Test
    void all26StrategiesCoveredByGoldenWithHits() {
        assertThat(expected).hasSize(26);
        assertThat(registry.size()).isEqualTo(26);
        for (BuiltinStrategy s : registry.all()) {
            Map<String, Set<String>> channels = expected.get(s.id());
            assertThat(channels).as("golden 缺策略 %s", s.id()).isNotNull();
            assertThat(channels.get(ENTRY)).as("golden 策略 %s entry 零命中", s.id())
                    .isNotEmpty();
        }
    }

    @Test
    void signalsMatchTspGoldenWithZeroDiffOnBothChannels() {
        // 评估面锚点：Java 侧有效 (symbol,date) 前缀窗口数 == 期望 enriched 行数
        int evaluatedPairs = barsBySymbol.values().stream().mapToInt(List::size).sum();
        assertThat(evaluatedPairs).isEqualTo(Fixtures.enrichedExpected().rowCount());

        Map<String, Map<String, Set<String>>> actual = evaluateAllStrategies();
        long entryHits = 0;
        long exitHits = 0;
        long expectedEntry = 0;
        long expectedExit = 0;
        for (String sid : actual.keySet()) {
            entryHits += actual.get(sid).get(ENTRY).size();
            exitHits += actual.get(sid).get(EXIT).size();
            expectedEntry += expected.get(sid).getOrDefault(ENTRY, Set.of()).size();
            expectedExit += expected.get(sid).getOrDefault(EXIT, Set.of()).size();
        }

        // 全策略 × 双通道：信号集逐标布尔比对（差异 = 0，元素级明细）
        assertThat(actual).as("策略集覆盖").containsOnlyKeys(expected.keySet());
        for (String sid : expected.keySet()) {
            assertThat(actual.get(sid).get(ENTRY))
                    .as("策略 %s entry 信号集差异（missing/extra）", sid)
                    .containsExactlyInAnyOrderElementsOf(
                            expected.get(sid).getOrDefault(ENTRY, Set.of()));
            assertThat(actual.get(sid).get(EXIT))
                    .as("策略 %s exit 信号集差异（missing/extra）", sid)
                    .containsExactlyInAnyOrderElementsOf(
                            expected.get(sid).getOrDefault(EXIT, Set.of()));
        }
        // 汇总量锚点（逐标差异已由上方断言给出元素明细）
        assertThat(entryHits + exitHits).isEqualTo(expectedEntry + expectedExit);
        assertThat(entryHits + exitHits).isPositive();
    }
}
