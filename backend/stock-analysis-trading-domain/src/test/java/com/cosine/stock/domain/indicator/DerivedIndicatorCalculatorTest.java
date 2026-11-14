package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 派生指标族口径单元测试（票 M4-04）。
 *
 * <p>口径 = TSP pipeline.compute_indicators 逐列镜像
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline e9359c4fa77e）：
 * <ul>
 *   <li>momentum_Nd = close/close.shift(N) − 1——前置 N 行 null；分母 0 → inf → null；</li>
 *   <li>emaN = ewm_mean(α=2/(N+1), adjust=False)——种子 = 首个 close，行 0 即非 null；</li>
 *   <li>annual_vol_20d = 日简单收益 rolling_std(20)（ddof=1）× √252——首行收益
 *       null 污染窗口 → 首个非 null 在第 21 行；</li>
 *   <li>amplitude = (high − low)/prev_close——首行 / 昨收 ≤ 0 → null；</li>
 *   <li>prev_close = close.shift(1)——首行 null；</li>
 *   <li>vol_ma10 = volume 的 rolling_mean(10)（含当日）——窗口不足或含 null → null；</li>
 *   <li>high_60d/low_60d = <b>close</b> 的 rolling_max/min(60)（含当日）——窗口不足 null。</li>
 * </ul>
 */
class DerivedIndicatorCalculatorTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);

    private static KlineRow row(LocalDate date, double close) {
        return row("600000.SH", date, close, 1000.0);
    }

    private static KlineRow row(LocalDate date, double close, Double volume) {
        return row("600000.SH", date, close, volume);
    }

    private static KlineRow row(String symbol, LocalDate date, double close, Double volume) {
        return new KlineRow(symbol, date, close, close, close, close, volume,
                volume == null ? null : volume * 10);
    }

    private static KlineRow ohlc(LocalDate date, double open, double high, double low, double close) {
        return new KlineRow("600000.SH", date, open, high, low, close, 1000.0, 10_000.0);
    }

    private static List<KlineRow> closes(double... values) {
        return IntStream.range(0, values.length)
                .mapToObj(i -> row(D0.plusDays(i), values[i]))
                .toList();
    }

    @Test
    void prevCloseIsShiftedCloseWithNullFirstRow() {
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(closes(10, 11, 12));
        assertThat(out.get(0).prevClose()).isNull();
        assertThat(out.get(1).prevClose()).isEqualTo(10.0);
        assertThat(out.get(2).prevClose()).isEqualTo(11.0);
    }

    @Test
    void momentumDenominatorIsNLaggedCloseNotPrevClose() {
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(
                closes(10, 11, 12, 13, 14, 20));

        for (int i = 0; i < 5; i++) {
            assertThat(out.get(i).momentum5d()).as("momentum_5d row %d", i).isNull();
        }
        // 行 5 = close_5/close_0 − 1 = 20/10 − 1（分母为 5 行前收盘，非 prev_close=14）
        assertThat(out.get(5).momentum5d()).isCloseTo(1.0, within(1e-12));
    }

    @Test
    void zeroLaggedCloseYieldsNullMomentum() {
        // shift 基准 0 → close/0 − 1 = inf → compute_all NaN/Inf 清洗 → null
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(
                closes(0, 1, 2, 3, 4, 5, 6));
        assertThat(out.get(5).momentum5d()).isNull();
        assertThat(out.get(6).momentum5d()).isCloseTo(6.0 / 1 - 1, within(1e-12));
    }

    @Test
    void emaSeedIsFirstCloseWithNoWarmupNull() {
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(
                closes(10, 20, 30, 40, 50, 60, 70, 80, 90, 100));

        double alpha5 = 2.0 / 6;
        // 行 0 = 种子 = 首个 close（非 SMA(5) 预热）
        assertThat(out.get(0).ema5()).isEqualTo(10.0);
        assertThat(out.get(0).ema60()).isEqualTo(10.0);
        // 闭式递推 y = α·x + (1−α)·y
        double expected = alpha5 * 20 + (1 - alpha5) * 10.0;
        assertThat(out.get(1).ema5()).isCloseTo(expected, within(1e-12));
    }

    @Test
    void annualVolWindowNullUntilTwentyOneRows() {
        double[] values = new double[30];
        for (int i = 0; i < 30; i++) {
            values[i] = 100 + (i % 2 == 0 ? 1 : -1);   // 交替 101/99：日收益非全同
        }
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(closes(values));

        for (int i = 0; i < 20; i++) {
            assertThat(out.get(i).annualVol20d()).as("annual_vol row %d", i).isNull();
        }
        // 行 20 起窗口 = 日收益行 1..20（首行收益 null 已移出；20 个非 null 值）——
        // 独立重算期望（ddof=1 样本 std × √252，非实现同一路径）
        double[] pct = new double[20];
        double sum = 0;
        for (int j = 1; j <= 20; j++) {
            pct[j - 1] = values[j] / values[j - 1] - 1;
            sum += pct[j - 1];
        }
        double mean = sum / 20;
        double sse = 0;
        for (double p : pct) {
            sse += (p - mean) * (p - mean);
        }
        double expected = Math.sqrt(sse / 19) * Math.sqrt(252.0);
        assertThat(out.get(20).annualVol20d()).isCloseTo(expected, within(1e-12));
        assertThat(out.get(21).annualVol20d()).isCloseTo(expected, within(1e-12));
    }

    @Test
    void amplitudeUsesPrevCloseWithNullAndNonPositiveGuards() {
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(List.of(
                ohlc(D0, 10, 11, 9, 10),
                ohlc(D0.plusDays(1), 10, 12, 8, 11),
                ohlc(D0.plusDays(2), 11, 13, 10, 12)));

        assertThat(out.get(0).amplitude()).isNull();                      // 首行 prev_close null
        assertThat(out.get(1).amplitude()).isCloseTo(4.0 / 10.0, within(1e-12));
        assertThat(out.get(2).amplitude()).isCloseTo(3.0 / 11.0, within(1e-12));

        // 昨收 ≤ 0 → null（when 谓词假分支 otherwise(None)）
        List<DerivedIndicators> zero = DerivedIndicatorCalculator.compute(List.of(
                ohlc(D0, 0, 0, 0, 0),
                ohlc(D0.plusDays(1), 1, 2, 0.5, 1)));
        assertThat(zero.get(1).amplitude()).isNull();
    }

    @Test
    void volMa10IncludesCurrentDayAndNullVolumePoisonsWindow() {
        List<KlineRow> rows = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            rows.add(row(D0.plusDays(i), 10 + i, 10.0 * (i + 1)));
        }
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(rows);
        assertThat(out.get(8).volMa10()).isNull();
        assertThat(out.get(9).volMa10()).isEqualTo(55.0);       // mean(10,20,…,100) 含当日
        assertThat(out.get(10).volMa10()).isEqualTo(65.0);      // mean(20,…,110)

        // 窗口含 null volume（未披露）→ 整窗 null
        List<KlineRow> withNull = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            withNull.add(row(D0.plusDays(i), 10 + i, i == 5 ? null : 10.0 * (i + 1)));
        }
        List<DerivedIndicators> outNull = DerivedIndicatorCalculator.compute(withNull);
        assertThat(outNull.get(9).volMa10()).isNull();          // 窗口 0..9 含 null
        assertThat(outNull.get(10).volMa10()).isNull();         // 窗口 1..10 仍含 null
    }

    @Test
    void highLow60dAreRollingCloseExtremesIncludingCurrentDay() {
        double[] values = new double[60];
        for (int i = 0; i < 60; i++) {
            values[i] = 50 + i;                                 // 单调升：max=当日 close，min=close_0
        }
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(closes(values));

        for (int i = 0; i < 59; i++) {
            assertThat(out.get(i).high60d()).as("high_60d row %d", i).isNull();
            assertThat(out.get(i).low60d()).as("low_60d row %d", i).isNull();
        }
        assertThat(out.get(59).high60d()).isEqualTo(109.0);     // close_59（含当日）
        assertThat(out.get(59).low60d()).isEqualTo(50.0);       // close_0

        // 极值取自 <b>close</b> 而非 high/low 价：high_60d 不含窗口内 high 价
        List<KlineRow> ohlcRows = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            double close = 50 + i;
            ohlcRows.add(new KlineRow("600000.SH", D0.plusDays(i),
                    close, close + 5, close - 5, close, 1000.0, 10_000.0));
        }
        List<DerivedIndicators> outOhlc = DerivedIndicatorCalculator.compute(ohlcRows);
        assertThat(outOhlc.get(59).high60d()).isEqualTo(109.0); // 非 high 价 114
        assertThat(outOhlc.get(59).low60d()).isEqualTo(50.0);   // 非 low 价 45
    }

    @Test
    void conveniencePathAppliesHaltFilterAndForwardAdjustmentBeforeDerived() {
        // raw close 全 10；除权事件在 D1（exFactor 2）→ 前复权 close = [5, 10, 10, 10]
        KlineRow halted = new KlineRow("600000.SH", D0.plusDays(3), 0, 0, 0, 10, 0.0, 0.0);
        List<KlineRow> raw = List.of(
                row(D0, 10, 100.0), row(D0.plusDays(1), 10, 200.0),
                row(D0.plusDays(2), 10, 300.0), halted);
        List<AdjustmentFactor> factors = List.of(
                new AdjustmentFactor("600000.SH", D0.plusDays(1), 2.0));

        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(raw, factors);

        // 停牌行（open=high=0 且 volume=amount=0）被剔除：只剩 3 行
        assertThat(out).hasSize(3);
        // 指标在复权价上计算：D1 的 momentum_5d 窗口不足、prev_close = 5（复权首收）
        assertThat(out.get(1).prevClose()).isEqualTo(5.0);
        assertThat(out.get(1).momentum5d()).isNull();
        // EMA 种子 = 复权首收 5，D1 = α·10 + (1−α)·5 = 20/3（递推在复权价上）
        assertThat(out.get(1).ema5()).isCloseTo(20.0 / 3, within(1e-12));
    }

    @Test
    void computeWithMultipleSymbolsGroupsIndependently() {
        List<KlineRow> raw = List.of(
                row("600000.SH", D0, 10, 10.0),
                row("600000.SH", D0.plusDays(1), 11, 20.0),
                row("000001.SZ", D0, 100, 1.0),
                row("000001.SZ", D0.plusDays(1), 101, 2.0));
        List<DerivedIndicators> out = DerivedIndicatorCalculator.compute(raw, List.of());
        assertThat(out).hasSize(4);
        // 第一组 D1：prev_close = 10
        assertThat(out.get(1).prevClose()).isEqualTo(10.0);
        // 第二组独立冷启动：首行 prev_close 仍为 null
        assertThat(out.get(2).prevClose()).isNull();
        assertThat(out.get(3).prevClose()).isEqualTo(100.0);
    }

    @Test
    void emptyInputYieldsEmptyOutput() {
        assertThat(DerivedIndicatorCalculator.compute(List.<KlineRow>of())).isEmpty();
        assertThat(DerivedIndicatorCalculator.compute(List.of(), List.of())).isEmpty();
    }
}
