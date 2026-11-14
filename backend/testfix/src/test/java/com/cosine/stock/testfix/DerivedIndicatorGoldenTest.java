package com.cosine.stock.testfix;

import com.cosine.stock.domain.indicator.DerivedIndicatorCalculator;
import com.cosine.stock.domain.indicator.DerivedIndicators;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 票 M4-04 实逻辑 golden：domain 派生指标族计算器
 * （{@link DerivedIndicatorCalculator}）对拍 vendored TSP
 * {@code compute_enriched} 真跑产出的指标期望切片
 * （expected/indicators/part.parquet 新增 16 列，生成脚本
 * {@code scripts/testfix/generate-fixtures.py --indicators-only}）。
 *
 * <p>被测管道（逐 symbol）：seed 原始日K → 停牌过滤（TSP filter_halt_days 同语义，
 * 种子实测无停牌行）→ 前复权（M1 票14 ForwardAdjustmentCalculator）→ 派生族 16 列。
 *
 * <p>对拍列（TSP pipeline.compute_indicators 逐列镜像，口径要点）：
 * momentum_5d..60d = close/close.shift(N) − 1（<b>分母基准 = N 行前收盘</b>，
 * 前置 N 行 null）；ema5..ema60 = ewm(α=2/(N+1), adjust=False)（<b>种子 = 首个
 * 复权 close</b>，行 0 即非 null）；annual_vol_20d = 日简单收益（close/prev − 1）
 * rolling_std(20)（ddof=1）× √252（首行收益 null 污染窗口 → <b>首个非 null 在
 * 第 21 行</b>）；amplitude = (high−low)/prev_close（首行/昨收 ≤ 0 → null）；
 * prev_close = close.shift(1)；vol_ma10 = 含当日 10 日均量（null 量污染整窗）；
 * high_60d/low_60d = <b>close</b> 的 60 日滚动极值（<b>含当日</b>，头部 59 行 null）。
 * <b>冷启动口径</b>：与票02/03 同源——窗口头部 null（warmup 期）本身参与比对
 * （NaN≡null 等价 + 浮点相对容差由 {@link GoldenCompare} 承载，禁止补零），
 * 20 标的 × 共 4684 行（每标的 198–241 行，停牌缺口各异）全量逐列逐行，无跳行。
 */
class DerivedIndicatorGoldenTest {

    static GoldenTable expected;
    static List<KlineRow> rawRows;
    static List<AdjustmentFactor> factors;
    /** symbol → 前复权升序行（锚点测试复用；停牌过滤 + 前复权与 golden 主路径同源）。 */
    static Map<String, List<KlineRow>> adjustedBySymbol;

    @BeforeAll
    static void load() {
        expected = Fixtures.expectedDerivedIndicators();
        rawRows = Fixtures.seedKline();
        factors = Fixtures.adjFactors();

        Map<String, List<KlineRow>> bySymbol = new HashMap<>();
        for (KlineRow row : rawRows) {
            bySymbol.computeIfAbsent(row.symbol(), s -> new ArrayList<>()).add(row);
        }
        Map<String, List<AdjustmentFactor>> factorsBySymbol = new HashMap<>();
        for (AdjustmentFactor f : factors) {
            factorsBySymbol.computeIfAbsent(f.symbol(), s -> new ArrayList<>()).add(f);
        }
        adjustedBySymbol = new LinkedHashMap<>();
        for (Map.Entry<String, List<KlineRow>> e : bySymbol.entrySet()) {
            adjustedBySymbol.put(e.getKey(), ForwardAdjustmentCalculator.forwardAdjust(
                    HaltDayFilter.filter(e.getValue()),
                    factorsBySymbol.getOrDefault(e.getKey(), List.of())));
        }
    }

    @Test
    void derivedIndicatorColumnsMatchTspComputeEnriched() {
        GoldenTable.Builder actual = GoldenTable.builder(Fixtures.DERIVED_INDICATOR_COLUMNS);
        for (Map.Entry<String, List<KlineRow>> e : adjustedBySymbol.entrySet()) {
            List<KlineRow> adjusted = e.getValue();
            List<DerivedIndicators> indicators = DerivedIndicatorCalculator.compute(adjusted);
            for (int i = 0; i < adjusted.size(); i++) {
                KlineRow row = adjusted.get(i);
                DerivedIndicators ind = indicators.get(i);
                actual.row(Fixtures.key(e.getKey(), row.date()),
                        e.getKey(), row.date(),
                        ind.momentum5d(), ind.momentum10d(), ind.momentum20d(),
                        ind.momentum30d(), ind.momentum60d(),
                        ind.ema5(), ind.ema10(), ind.ema20(), ind.ema30(), ind.ema60(),
                        ind.annualVol20d(), ind.amplitude(), ind.prevClose(),
                        ind.volMa10(), ind.high60d(), ind.low60d());
            }
        }

        // 覆盖锚点：期望切片全量键覆盖（种子无停牌行——无行被过滤丢弃）
        assertThat(rawRows).hasSize(expected.rowCount());
        GoldenCompare.assertMatches(expected, actual.build());
    }

    /**
     * 期望切片确含各族 warmup null（冷启动口径行使 + warmup 期 null 不补零锚定）：
     * 20 标的 ×（momentum_Nd 首置 N 行 / ema 行 0 即值 / annual_vol 首置 20 行 /
     * high_low_60d 首置 59 行 / prev_close·amplitude 首行 / vol_ma10 首置 9 行）。
     */
    @Test
    void expectedFixtureCarriesFamilySpecificWarmUpNulls() {
        int symbols = 20;
        assertThat(nullCount("momentum_5d")).isEqualTo((long) symbols * 5);
        assertThat(nullCount("momentum_10d")).isEqualTo((long) symbols * 10);
        assertThat(nullCount("momentum_20d")).isEqualTo((long) symbols * 20);
        assertThat(nullCount("momentum_30d")).isEqualTo((long) symbols * 30);
        assertThat(nullCount("momentum_60d")).isEqualTo((long) symbols * 60);
        for (String col : new String[]{"ema5", "ema10", "ema20", "ema30", "ema60"}) {
            assertThat(nullCount(col)).as("%s 行 0 即值（种子 = 首个 close）", col).isZero();
        }
        // 日收益首行 null 污染 20 日 std 窗 → 首个非 null 在第 21 行（TSP rolling null 语义）
        assertThat(nullCount("annual_vol_20d")).isEqualTo((long) symbols * 20);
        assertThat(nullCount("prev_close")).isEqualTo((long) symbols);
        assertThat(nullCount("amplitude")).isEqualTo((long) symbols);
        assertThat(nullCount("vol_ma10")).isEqualTo((long) symbols * 9);
        assertThat(nullCount("high_60d")).isEqualTo((long) symbols * 59);
        assertThat(nullCount("low_60d")).isEqualTo((long) symbols * 59);
    }

    /**
     * EMA 种子锚点（对拍证据）：每个 emaN 列的<b>行 0</b>（该标的首行）= 首个复权
     * close——五档 EMA 共享同一种子（adjust=False 闭式递推，无 SMA 预热）。
     * 容差 1e-9：期望切片 close 来自 TSP 前复权落盘，重放复权允许 ULP 级浮点差。
     */
    @Test
    void emaSeedEqualsFirstAdjustedClose() {
        for (String col : new String[]{"ema5", "ema10", "ema20", "ema30", "ema60"}) {
            for (Map.Entry<String, List<KlineRow>> e : adjustedBySymbol.entrySet()) {
                String key = Fixtures.key(e.getKey(), e.getValue().get(0).date());
                assertThat((Double) expected.value(key, col))
                        .as("%s %s 行 0 = 首个复权 close", e.getKey(), col)
                        .isCloseTo(e.getValue().get(0).close(), within(1e-9));
            }
        }
    }

    /** momentum 分母基准锚点（对拍证据）：momentum_5d 首个非 null 行（= 行 5）
     * = close_5 / close_0 − 1——分母是 <b>N 行前收盘</b>而非 prev_close。 */
    @Test
    void momentumDenominatorIsLaggedCloseNotPrevClose() {
        for (Map.Entry<String, List<KlineRow>> e : adjustedBySymbol.entrySet()) {
            List<KlineRow> adjusted = e.getValue();
            String key = Fixtures.key(e.getKey(), adjusted.get(5).date());
            Double momentum5 = (Double) expected.value(key, "momentum_5d");
            double lagged = adjusted.get(5).close() / adjusted.get(0).close() - 1;
            assertThat(momentum5)
                    .as("%s momentum_5d 行 5 = close_5/close_0 − 1（分母非 prev_close）", e.getKey())
                    .isNotNull()
                    .isCloseTo(lagged, within(1e-9));
        }
    }

    /** high_60d/low_60d 窗口边界锚点（对拍证据）：首个非 null 行（行 59）
     * = 前 60 行收盘（<b>含当日</b> close_0..close_59）的极值。容差 1e-9：重放复权
     * 与落盘切片间允许 ULP 级浮点差。 */
    @Test
    void highLow60dWindowIncludesCurrentDay() {
        for (Map.Entry<String, List<KlineRow>> e : adjustedBySymbol.entrySet()) {
            List<KlineRow> adjusted = e.getValue();
            String key = Fixtures.key(e.getKey(), adjusted.get(59).date());
            double max = Double.NEGATIVE_INFINITY;
            double min = Double.POSITIVE_INFINITY;
            for (int i = 0; i <= 59; i++) {
                double c = adjusted.get(i).close();
                max = Math.max(max, c);
                min = Math.min(min, c);
            }
            assertThat((Double) expected.value(key, "high_60d"))
                    .as("%s high_60d 行 59 = close_0..59 极大（含当日）", e.getKey())
                    .isCloseTo(max, within(1e-9));
            assertThat((Double) expected.value(key, "low_60d"))
                    .as("%s low_60d 行 59 = close_0..59 极小（含当日）", e.getKey())
                    .isCloseTo(min, within(1e-9));
        }
    }

    private long nullCount(String column) {
        return expected.keys().stream()
                .filter(k -> expected.value(k, column) == null).count();
    }
}
