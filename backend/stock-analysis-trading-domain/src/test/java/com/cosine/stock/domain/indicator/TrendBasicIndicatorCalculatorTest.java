package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;

import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 趋势/基础族指标口径单元测试（票 M2-02）。
 *
 * <p>口径 = TSP pipeline.compute_indicators 逐列镜像
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline e9359c4fa77e）：
 * <ul>
 *   <li>maN = 复权 close 的 rolling_mean(N)（min_periods=N）——窗口不足 null；</li>
 *   <li>vol_ma5 = volume 的 rolling_mean(5)（含当日）——窗口不足或窗口内含
 *       null volume（未披露）→ null（polars：null 污染整个窗口）；</li>
 *   <li>vol_ratio_5d = volume / 前 5 日均量（shift(1).rolling_mean(5)，<b>不含当日</b>）
 *       ——不足 5 个前置量 null；分母 0 → inf → compute_all 的 NaN/Inf 清洗 → null；</li>
 *   <li>change_pct = close/close.shift(1) − 1（复权价）——首行 null；昨收 0 → inf → null；</li>
 *   <li>全部浮点列：NaN/Inf → null（compute_all 落盘前清洗语义）。</li>
 * </ul>
 */
class TrendBasicIndicatorCalculatorTest {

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

    private static List<KlineRow> closes(double... values) {
        return IntStream.range(0, values.length)
                .mapToObj(i -> row(D0.plusDays(i), values[i]))
                .toList();
    }

    @Test
    void maWindowsRampUpWithNullUntilFullWindow() {
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(closes(1, 2, 3, 4, 5, 6, 7, 8, 9, 10));

        assertThat(out).hasSize(10);
        for (int i = 0; i < 4; i++) {
            assertThat(out.get(i).ma5()).as("ma5 row %d", i).isNull();
        }
        assertThat(out.get(4).ma5()).isEqualTo(3.0);
        assertThat(out.get(9).ma5()).isEqualTo(8.0);

        for (int i = 0; i < 9; i++) {
            assertThat(out.get(i).ma10()).as("ma10 row %d", i).isNull();
        }
        assertThat(out.get(9).ma10()).isEqualTo(5.5);
    }

    @Test
    void ma20AndMa60WindowsNullUntilFull() {
        int n = 60;
        List<KlineRow> rows = closes(IntStream.rangeClosed(1, n).asDoubleStream().toArray());
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(rows);

        assertThat(out.get(18).ma20()).isNull();
        assertThat(out.get(19).ma20()).isEqualTo(10.5);   // mean(1..20)
        assertThat(out.get(28).ma30()).isNull();
        assertThat(out.get(29).ma30()).isEqualTo(15.5);   // mean(1..30)
        assertThat(out.get(59).ma30()).isEqualTo(45.5);   // mean(31..60)
        assertThat(out.get(58).ma60()).isNull();
        assertThat(out.get(59).ma60()).isEqualTo(30.5);   // mean(1..60)
    }

    @Test
    void volMa5IncludesCurrentDay() {
        List<KlineRow> rows = List.of(
                row(D0, 1, 10.0), row(D0.plusDays(1), 2, 20.0), row(D0.plusDays(2), 3, 30.0),
                row(D0.plusDays(3), 4, 40.0), row(D0.plusDays(4), 5, 50.0), row(D0.plusDays(5), 6, 100.0));
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(rows);

        assertThat(out.get(3).volMa5()).isNull();
        assertThat(out.get(4).volMa5()).isEqualTo(30.0);      // mean(10..50) 含当日
        assertThat(out.get(5).volMa5()).isEqualTo(48.0);      // mean(20..100)
    }

    @Test
    void volRatioUsesPreviousFiveDaysExcludingToday() {
        List<KlineRow> rows = List.of(
                row(D0, 1, 10.0), row(D0.plusDays(1), 2, 20.0), row(D0.plusDays(2), 3, 30.0),
                row(D0.plusDays(3), 4, 40.0), row(D0.plusDays(4), 5, 50.0), row(D0.plusDays(5), 6, 100.0));
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(rows);

        for (int i = 0; i <= 4; i++) {
            assertThat(out.get(i).volRatio5d()).as("vol_ratio_5d row %d", i).isNull();
        }
        // 第 6 行起可比：今日量 / 前 5 日均量（不含当日）
        assertThat(out.get(5).volRatio5d()).isCloseTo(100.0 / 30.0, within(1e-12));
    }

    @Test
    void nullVolumePoisonsVolumeWindows() {
        List<KlineRow> rows = List.of(
                row(D0, 1, 10.0), row(D0.plusDays(1), 2, null), row(D0.plusDays(2), 3, 30.0),
                row(D0.plusDays(3), 4, 40.0), row(D0.plusDays(4), 5, 50.0), row(D0.plusDays(5), 6, 60.0),
                row(D0.plusDays(6), 7, 70.0));
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(rows);

        // polars rolling_mean：窗口内含 null → 整窗 null（null 污染）
        assertThat(out.get(4).volMa5()).isNull();            // 窗口含 null volume
        assertThat(out.get(5).volMa5()).isNull();            // 窗口仍含 null
        assertThat(out.get(6).volMa5()).isEqualTo(50.0);     // 窗口 30..70 全有效
        // vol_ratio 分母（前 5 量）含 null → null，直至 null 移出分母窗口
        assertThat(out.get(5).volRatio5d()).isNull();
        assertThat(out.get(6).volRatio5d()).isNull();
    }

    @Test
    void changePctNullOnFirstRowAndComputedOnAdjustedCloses() {
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(closes(10, 11, 9.9));

        assertThat(out.get(0).changePct()).isNull();
        assertThat(out.get(1).changePct()).isCloseTo(0.10, within(1e-12));
        assertThat(out.get(2).changePct()).isCloseTo(9.9 / 11 - 1, within(1e-12));
    }

    @Test
    void zeroPreviousCloseYieldsNullChangePct() {
        // 昨收 0 → close/0 = ±inf → compute_all NaN/Inf 清洗 → null
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(closes(0, 10));
        assertThat(out.get(1).changePct()).isNull();
    }

    @Test
    void zeroVolumeWindowYieldsNullVolRatio() {
        // 分母（前 5 日均量）为 0 → x/0 = inf → NaN/Inf 清洗 → null
        List<KlineRow> rows = List.of(
                row(D0, 1, 0.0), row(D0.plusDays(1), 2, 0.0), row(D0.plusDays(2), 3, 0.0),
                row(D0.plusDays(3), 4, 0.0), row(D0.plusDays(4), 5, 0.0), row(D0.plusDays(5), 6, 100.0));
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(rows);
        assertThat(out.get(5).volRatio5d()).isNull();
    }

    @Test
    void conveniencePathAppliesHaltFilterAndForwardAdjustmentBeforeIndicators() {
        // raw close 全 10；除权事件在 D1（exFactor 2）→ 前复权 close = [5, 10, 10, 10]
        // （D0 在事件前 → 10/2；D1 起事件不在其后 → 原价）
        KlineRow halted = new KlineRow("600000.SH", D0.plusDays(3), 0, 0, 0, 10, 0.0, 0.0);
        List<KlineRow> raw = List.of(
                row(D0, 10, 100.0), row(D0.plusDays(1), 10, 200.0),
                row(D0.plusDays(2), 10, 300.0), halted);
        List<AdjustmentFactor> factors = List.of(
                new AdjustmentFactor("600000.SH", D0.plusDays(1), 2.0));

        List<TrendBasicIndicators> out =
                TrendBasicIndicatorCalculator.compute(raw, factors);

        // 停牌行（open=high=0 且 volume=amount=0）被剔除：只剩 3 行
        assertThat(out).hasSize(3);
        // 指标在复权价上计算：D1 的 change_pct = 10/5 − 1 = 1.0
        assertThat(out.get(1).changePct()).isCloseTo(1.0, within(1e-12));
        // vol_ma5 窗口不足（仅 3 行）
        assertThat(out.get(2).volMa5()).isNull();
        // vol_ratio（前 5 日均量）窗口不足
        assertThat(out.get(2).volRatio5d()).isNull();
    }

    @Test
    void computeWithMultipleSymbolsGroupsIndependently() {
        List<KlineRow> raw = List.of(
                row("600000.SH", D0, 10, 10.0),
                row("600000.SH", D0.plusDays(1), 11, 20.0),
                row("600000.SH", D0.plusDays(2), 12, 30.0),
                row("000001.SZ", D0, 100, 1.0),
                row("000001.SZ", D0.plusDays(1), 101, 2.0),
                row("000001.SZ", D0.plusDays(2), 102, 3.0));
        List<TrendBasicIndicators> out = TrendBasicIndicatorCalculator.compute(raw, List.of());
        assertThat(out).hasSize(6);
        // 第一组（600000.SH 前 3 行）：change_pct 按 10→11→12
        assertThat(out.get(0).changePct()).isNull();
        assertThat(out.get(1).changePct()).isCloseTo(0.1, within(1e-12));
        // 第二组独立冷启动：change_pct 首行仍为 null
        assertThat(out.get(3).changePct()).isNull();
        assertThat(out.get(4).changePct()).isCloseTo(0.01, within(1e-12));
    }

    @Test
    void emptyInputYieldsEmptyOutput() {
        assertThat(TrendBasicIndicatorCalculator.compute(List.<KlineRow>of())).isEmpty();
        assertThat(TrendBasicIndicatorCalculator.compute(List.of(), List.of())).isEmpty();
    }
}
