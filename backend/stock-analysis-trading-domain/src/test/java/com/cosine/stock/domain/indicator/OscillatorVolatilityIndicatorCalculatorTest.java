package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 振荡/波动族指标口径单元测试（票 M2-03）。
 *
 * <p>口径 = TSP pipeline.compute_indicators 逐列镜像
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline e9359c4fa77e）：
 * <ul>
 *   <li>macd：_ema12/_ema26 = 复权 close 的 ewm_mean(alpha=2/(N+1), adjust=False)
 *       —— 种子 = 首个 close，y = α·x + (1−α)·y_prev；macd_dif = ema12 − ema26
 *       （<b>行 0 即非 null</b>，dif₀ = 0）；macd_dea = dif 的 EMA9（种子 = dif₀ = 0）；
 *       macd_hist = (dif − dea) × 2；</li>
 *   <li>rsi_6/14/24（<b>TSP 实际窗口 6/14/24，无 rsi_12</b>）：Wilder 平滑
 *       ewm_mean(alpha=1/n, adjust=False) 作用于 gain/loss；首行 diff=null →
 *       gain=loss=0（plars when(null)→otherwise(0) 语义），故 RSI 行 0 = 0、
 *       无预热 null；avg_loss==0 时分母以 1e-12 替代；
 *       rsi = 100 − 100/(1 + avg_gain/avg_loss)；</li>
 *   <li>boll_upper/lower（<b>TSP 无 boll_mid 列——mid 即 ma20</b>）：
 *       ma20 ± 2×rolling_std(20)（样本标准差 ddof=1），行数 &lt; 20 → null；</li>
 *   <li>kdj_k/d/j：RSV = when(hn9 − ln9 &gt; 0).then(100×(close − ln9)/(hn9 − ln9))，
 *       否则 null（9 日窗，行数 &lt; 9 → null，即 <b>头部 8 行 null</b>）；
 *       K = EMA(RSV, α=1/3, ignore_nulls)——<b>种子 = 首个 RSV，非 50</b>，
 *       RSV null 日（<b>9 日窗 high==low 零区间</b>——场内货币 ETF/长期无成交标的）
 *       输出 null、状态结转，后续恢复递推（upstream cc48d51c2 零分母守卫回移植，
 *       checkpoint 2026-09-11；旧口径 0/0=NaN 经 EMA 递推永久污染已废弃）；
 *       D = EMA(K, α=1/3, ignore_nulls) 种子 = 首个 K；J = 3K − 2D；</li>
 *   <li>atr_14：TR = max(high−low, |high−prev_close|, |low−prev_close|)
 *       （首行 prev_close null → max_horizontal 忽略 null → TR = high−low），
 *       Wilder 平滑 ewm_mean(alpha=1/14, adjust=False)（种子 = 首个 TR，
 *       行 0 即非 null）；</li>
 *   <li>全部浮点列：NaN/Inf → null（compute_all 落盘前清洗语义）。</li>
 * </ul>
 */
class OscillatorVolatilityIndicatorCalculatorTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 5);

    private static KlineRow bar(LocalDate date, double open, double high, double low, double close) {
        return new KlineRow("600000.SH", date, open, high, low, close, 1000.0, 10000.0);
    }

    /** flat bar：open=high=low=close。 */
    private static KlineRow flat(LocalDate date, double close) {
        return bar(date, close, close, close, close);
    }

    private static List<KlineRow> flats(double... closes) {
        return java.util.stream.IntStream.range(0, closes.length)
                .mapToObj(i -> flat(D0.plusDays(i), closes[i])).toList();
    }

    @Test
    void macdClosedFormRecursionSeedsAtFirstClose() {
        List<OscillatorVolatilityIndicators> out =
                OscillatorVolatilityIndicatorCalculator.compute(flats(10, 11, 12));

        // 行 0：ema12 = ema26 = close₀ → dif = dea = hist = 0（非 null）
        assertThat(out.get(0).macdDif()).isEqualTo(0.0);
        assertThat(out.get(0).macdDea()).isEqualTo(0.0);
        assertThat(out.get(0).macdHist()).isEqualTo(0.0);

        // 行 1：ema12 = 2/13·11 + 11/13·10；ema26 = 2/27·11 + 25/27·10
        double ema12 = 2.0 / 13.0 * 11 + (1 - 2.0 / 13.0) * 10;
        double ema26 = 2.0 / 27.0 * 11 + (1 - 2.0 / 27.0) * 10;
        double dif = ema12 - ema26;
        double dea = 0.2 * dif + (1 - 0.2) * 0.0;   // EMA9 种子 = dif₀ = 0
        assertThat(out.get(1).macdDif()).isCloseTo(dif, within(1e-12));
        assertThat(out.get(1).macdDea()).isCloseTo(dea, within(1e-12));
        assertThat(out.get(1).macdHist()).isCloseTo((dif - dea) * 2, within(1e-12));

        // 行 2：闭式递推一步
        double e12 = 2.0 / 13.0 * 12 + (1 - 2.0 / 13.0) * ema12;
        double e26 = 2.0 / 27.0 * 12 + (1 - 2.0 / 27.0) * ema26;
        double dif2 = e12 - e26;
        assertThat(out.get(2).macdDif()).isCloseTo(dif2, within(1e-12));
        assertThat(out.get(2).macdDea()).isCloseTo(0.2 * dif2 + 0.8 * dea, within(1e-12));
    }

    @Test
    void rsiWilderSmoothingWithZeroSeedAtFirstRow() {
        List<OscillatorVolatilityIndicators> out =
                OscillatorVolatilityIndicatorCalculator.compute(flats(10, 11, 10));

        // 行 0：diff null → gain=loss=0 → avg 全 0 → rsi = 0（非 null）
        assertThat(out.get(0).rsi6()).isEqualTo(0.0);
        assertThat(out.get(0).rsi14()).isEqualTo(0.0);
        assertThat(out.get(0).rsi24()).isEqualTo(0.0);

        // 行 1：gain=1, loss=0 → avg_loss==0 → 分母 1e-12 → rsi ≈ 100
        assertThat(out.get(1).rsi6()).isCloseTo(100.0, within(1e-6));

        // 行 2（[10,11,10]）：avgGain6 = 5/6×(1/6)，avgLoss6 = 1/6
        // rsi6 = 100 − 100/(1 + (5/36)/(1/6)) = 500/11
        double rsi6 = 100 - 100 / (1 + (5.0 / 36) / (1.0 / 6));
        double rsi14 = 100 - 100 / (1 + (13.0 / 196) / (1.0 / 14));
        assertThat(out.get(2).rsi6()).isCloseTo(rsi6, within(1e-12));
        assertThat(out.get(2).rsi14()).isCloseTo(rsi14, within(1e-12));
        // 窗口越长平滑越慢 → 中位回落幅度更接近 50（14 日比 6 日更靠近 50）
        assertThat(out.get(2).rsi14()).isGreaterThan(out.get(2).rsi6());
        assertThat(out.get(2).rsi24()).isGreaterThan(out.get(2).rsi14());
    }

    @Test
    void rsiPureDownTrendStaysZeroExactly() {
        // 纯下跌：avg_gain 恒 0 → rsi = 100 − 100/(1+0/1e-12) = 0（精确）
        List<OscillatorVolatilityIndicators> out =
                OscillatorVolatilityIndicatorCalculator.compute(flats(10, 9, 8, 7));
        for (int i = 0; i < 4; i++) {
            assertThat(out.get(i).rsi6()).as("rsi6 row %d", i).isEqualTo(0.0);
        }
    }

    @Test
    void bollUsesMa20PlusMinusTwoSampleStdRampingUp19Nulls() {
        // closes 1..20：mean = 10.5，样本方差 = 665/19 = 35 → std = √35
        double[] closes = java.util.stream.IntStream.rangeClosed(1, 20).asDoubleStream().toArray();
        List<OscillatorVolatilityIndicators> out = OscillatorVolatilityIndicatorCalculator.compute(flats(closes));

        for (int i = 0; i < 19; i++) {
            assertThat(out.get(i).bollUpper()).as("boll_upper row %d", i).isNull();
            assertThat(out.get(i).bollLower()).as("boll_lower row %d", i).isNull();
        }
        assertThat(out.get(19).bollUpper()).isCloseTo(10.5 + 2 * Math.sqrt(35), within(1e-12));
        assertThat(out.get(19).bollLower()).isCloseTo(10.5 - 2 * Math.sqrt(35), within(1e-12));
    }

    @Test
    void bollRollsForwardWindowAndZeroStdWindowCollapsesToMean() {
        // 21 行 1..21：末行窗口 = 2..21 → mean = 11.5，方差仍 35
        double[] closes = java.util.stream.IntStream.rangeClosed(1, 21).asDoubleStream().toArray();
        List<OscillatorVolatilityIndicators> out = OscillatorVolatilityIndicatorCalculator.compute(flats(closes));
        assertThat(out.get(20).bollUpper()).isCloseTo(11.5 + 2 * Math.sqrt(35), within(1e-12));

        // 窗口内全等 → std = 0 → upper = lower = mean（ddof=1 下 0/19 = 0，非 null）
        List<OscillatorVolatilityIndicators> flat =
                OscillatorVolatilityIndicatorCalculator.compute(flats(10, 10, 10, 10, 10, 10, 10, 10, 10,
                        10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10));
        assertThat(flat.get(19).bollUpper()).isEqualTo(10.0);
        assertThat(flat.get(19).bollLower()).isEqualTo(10.0);
    }

    @Test
    void kdjSeedsAtFirstRsvWithEightNullRampUp() {
        // 10 行：close = 1..10，high = close+0.5，low = close−0.5
        List<KlineRow> rows = java.util.stream.IntStream.rangeClosed(1, 10)
                .mapToObj(i -> bar(D0.plusDays(i - 1), i, i + 0.5, i - 0.5, i)).toList();
        // 追加第 11 行打破区间：close = 5（窗口 rows 2..10：ln = 1.5, hn = 9.5）
        rows = new java.util.ArrayList<>(rows);
        rows.add(bar(D0.plusDays(10), 5, 5.5, 4.5, 5));
        List<OscillatorVolatilityIndicators> out = OscillatorVolatilityIndicatorCalculator.compute(rows);

        for (int i = 0; i < 8; i++) {
            assertThat(out.get(i).kdjK()).as("kdj_k row %d", i).isNull();
            assertThat(out.get(i).kdjD()).as("kdj_d row %d", i).isNull();
            assertThat(out.get(i).kdjJ()).as("kdj_j row %d", i).isNull();
        }
        // 行 8：首个 RSV 直接作为 K/D 种子（非 50）；J = 3K−2D = K
        double rsv8 = 100.0 * (9 - 0.5) / (9.5 - 0.5);
        assertThat(out.get(8).kdjK()).isCloseTo(rsv8, within(1e-12));
        assertThat(out.get(8).kdjD()).isCloseTo(rsv8, within(1e-12));
        assertThat(out.get(8).kdjJ()).isCloseTo(rsv8, within(1e-12));

        // 行 9：窗口 1.5..10.5 → rsv 同值（区间等宽）→ K/D 不动
        double rsv9 = 100.0 * (10 - 1.5) / (10.5 - 1.5);
        assertThat(rsv9).isCloseTo(rsv8, within(1e-12));
        assertThat(out.get(9).kdjK()).isCloseTo(rsv8, within(1e-12));

        // 行 10：窗口 rows 2..10（ln = 2.5, hn = 10.5）→ RSV 跳落，
        // K = rsv/3 + K_prev·2/3 递推，D 同理平滑，J = 3K − 2D
        double rsv10 = 100.0 * (5 - 2.5) / (10.5 - 2.5);
        double k10 = 1.0 / 3.0 * rsv10 + (1 - 1.0 / 3.0) * out.get(9).kdjK();
        double d10 = 1.0 / 3.0 * k10 + (1 - 1.0 / 3.0) * out.get(9).kdjD();
        assertThat(out.get(10).kdjK()).isCloseTo(k10, within(1e-12));
        assertThat(out.get(10).kdjD()).isCloseTo(d10, within(1e-12));
        assertThat(out.get(10).kdjJ()).isCloseTo(3 * out.get(10).kdjK() - 2 * out.get(10).kdjD(),
                within(1e-12));
    }

    @Test
    void kdjZeroRangeWindowSkipsRecursionAndSeedsAtRecovery() {
        // 12 根一字板（high = low = close）：行 8 起区间 0 → RSV 置空（EWM 跳过，
        // 状态未播种）→ K/D/J null；行 12 恢复波动（窗口 rows 4..12：ln=8, hn=12）
        // → 首个非空 RSV = 100×(10−8)/(12−8) = 50 直接作 K/D 种子，J = K
        double[] flat = new double[12];
        java.util.Arrays.fill(flat, 10.0);
        List<KlineRow> rows = new java.util.ArrayList<>(flats(flat));
        rows.add(bar(D0.plusDays(12), 10, 12, 8, 10));   // 恢复波动
        List<OscillatorVolatilityIndicators> out = OscillatorVolatilityIndicatorCalculator.compute(rows);

        for (int i = 0; i < 8; i++) {
            assertThat(out.get(i).kdjK()).as("kdj_k row %d (预热)", i).isNull();
        }
        for (int i = 8; i <= 11; i++) {
            assertThat(out.get(i).kdjK()).as("kdj_k row %d (零区间置空)", i).isNull();
            assertThat(out.get(i).kdjD()).as("kdj_d row %d (零区间置空)", i).isNull();
            assertThat(out.get(i).kdjJ()).as("kdj_j row %d (零区间置空)", i).isNull();
        }
        // 恢复日：种子 = 当日 RSV（非 50 惯例、非结转污染值）
        assertThat(out.get(12).kdjK()).isCloseTo(50.0, within(1e-12));
        assertThat(out.get(12).kdjD()).isCloseTo(50.0, within(1e-12));
        assertThat(out.get(12).kdjJ()).isCloseTo(50.0, within(1e-12));
    }

    @Test
    void kdjFlatRangeRecoversAfterSeededViaSkipCarryState() {
        // 上游 backend/tests/test_kdj_flat_range.py 场景复刻（upstream cc48d51c2）：
        // 已播种后进入 9 日平盘窗（offsets 12..20），该窗滚出后必须恢复递推而非
        // 永久 NaN；skip 语义 = K/D 状态结转自最后一个非空日（row 19）。
        List<KlineRow> rows = new java.util.ArrayList<>();
        double close = 10.0;
        for (int offset = 0; offset < 40; offset++) {
            double open;
            double high;
            double low;
            if (offset >= 12 && offset < 21) {
                open = high = low = close;   // 平盘：high = low = close（close 不动）
            } else {
                close = close * (1.0 + 0.01 * Math.sin(offset / 3.0));
                open = close;
                high = close * 1.02;
                low = close * 0.98;
            }
            rows.add(new KlineRow("511990.SH", D0.plusDays(offset), open, high, low, close,
                    1000.0, 10000.0));
        }
        List<OscillatorVolatilityIndicators> out = OscillatorVolatilityIndicatorCalculator.compute(rows);

        // 前 8 行预热 null；第 9 平盘日（row 20）RSV 无定义 → null
        for (int i = 0; i < 8; i++) {
            assertThat(out.get(i).kdjK()).as("kdj_k row %d (预热)", i).isNull();
        }
        assertThat(out.get(20).kdjK()).as("平盘末日置空").isNull();
        assertThat(out.get(20).kdjD()).isNull();
        assertThat(out.get(20).kdjJ()).isNull();
        // 平盘窗滚出后全部恢复（非永久 NaN）
        for (int i = 21; i < 40; i++) {
            assertThat(out.get(i).kdjK()).as("kdj_k row %d (恢复)", i).isNotNull();
            assertThat(out.get(i).kdjD()).as("kdj_d row %d (恢复)", i).isNotNull();
            assertThat(out.get(i).kdjJ()).as("kdj_j row %d (恢复)", i).isNotNull();
        }
        assertThat(out.stream().filter(r -> r.kdjK() == null).count()).isEqualTo(9);

        // skip 结转闭式：K[21] = α·RSV[21] + (1−α)·K[19]（row 20 被跳过，非 NaN 接力）
        double k19 = out.get(19).kdjK();
        double d19 = out.get(19).kdjD();
        double ln21 = rows.subList(13, 22).stream().mapToDouble(KlineRow::low).min().orElseThrow();
        double hn21 = rows.subList(13, 22).stream().mapToDouble(KlineRow::high).max().orElseThrow();
        double rsv21 = 100.0 * (rows.get(21).close() - ln21) / (hn21 - ln21);
        double k21 = 1.0 / 3.0 * rsv21 + (1 - 1.0 / 3.0) * k19;
        double d21 = 1.0 / 3.0 * k21 + (1 - 1.0 / 3.0) * d19;
        assertThat(out.get(21).kdjK()).isCloseTo(k21, within(1e-10));
        assertThat(out.get(21).kdjD()).isCloseTo(d21, within(1e-10));
        assertThat(out.get(21).kdjJ()).isCloseTo(3 * k21 - 2 * d21, within(1e-10));

        // polars 1.44 真值锚点（生成脚本同 upstream 测试数据，math.sin 与 numpy.sin
        // 仅 ulp 级差异）：K[8..19] 锁定既有口径（upstream test_kdj_before_flat_window_
        // is_unchanged 向量），恢复日锁定新口径数值。
        double[] preFlatK = {79.038803, 78.910706, 77.639870, 73.898865, 69.964340,
                65.401917, 59.955997, 54.126106, 50.239616, 47.648457, 46.534885, 47.689919};
        for (int i = 8; i <= 19; i++) {
            assertThat(out.get(i).kdjK()).as("kdj_k row %d (polars 锚点)", i)
                    .isCloseTo(preFlatK[i - 8], within(1e-3));
        }
        assertThat(out.get(21).kdjK()).isCloseTo(48.459966, within(1e-3));
        assertThat(out.get(21).kdjD()).isCloseTo(49.978320, within(1e-3));
        assertThat(out.get(21).kdjJ()).isCloseTo(45.423257, within(1e-3));
        assertThat(out.get(22).kdjK()).isCloseTo(51.873937, within(1e-3));
    }

    @Test
    void atrFirstRowIsHighMinusLowThenWilderRecursion() {
        List<KlineRow> rows = List.of(
                bar(D0, 11, 12, 10, 11),
                bar(D0.plusDays(1), 12.5, 13, 10.5, 12.8),
                bar(D0.plusDays(2), 13, 14, 11, 13));
        List<OscillatorVolatilityIndicators> out = OscillatorVolatilityIndicatorCalculator.compute(rows);

        // 行 0：prev_close null → max_horizontal 忽略 null → TR = high − low
        assertThat(out.get(0).atr14()).isEqualTo(2.0);
        // 行 1：TR = max(2.5, |13−11|=2, |10.5−11|=0.5) = 2.5 → atr = tr/14 + 2·13/14
        double atr1 = 1.0 / 14.0 * 2.5 + (1 - 1.0 / 14.0) * 2.0;
        assertThat(out.get(1).atr14()).isCloseTo(atr1, within(1e-12));
        // 行 2：TR = max(3, |14−12.8|=1.2, |11−12.8|=1.8) = 3
        assertThat(out.get(2).atr14()).isCloseTo(1.0 / 14.0 * 3.0 + (1 - 1.0 / 14.0) * atr1,
                within(1e-12));
    }

    @Test
    void warmUpNullCountsPerColumnFamily() {
        // 带振幅的 30 根（high/low 偏离 close，避免 KDJ 零区间 NaN 路径）
        List<KlineRow> rows = java.util.stream.IntStream.rangeClosed(1, 30)
                .mapToObj(i -> bar(D0.plusDays(i - 1), i, i + 1, i - 1, i)).toList();
        List<OscillatorVolatilityIndicators> out = OscillatorVolatilityIndicatorCalculator.compute(rows);

        long bollNulls = out.stream().filter(r -> r.bollUpper() == null).count();
        long kdjNulls = out.stream().filter(r -> r.kdjK() == null).count();
        long macdNulls = out.stream().filter(r -> r.macdDif() == null || r.macdDea() == null
                || r.macdHist() == null).count();
        long rsiNulls = out.stream().filter(r -> r.rsi6() == null || r.rsi14() == null
                || r.rsi24() == null).count();
        long atrNulls = out.stream().filter(r -> r.atr14() == null).count();
        assertThat(bollNulls).isEqualTo(19);   // 20 日窗
        assertThat(kdjNulls).isEqualTo(8);     // 9 日窗
        assertThat(macdNulls).isZero();        // EMA 行 0 即产出
        assertThat(rsiNulls).isZero();         // 种子 0 语义行 0 即产出
        assertThat(atrNulls).isZero();         // TR = high−low 行 0 即产出
    }

    @Test
    void coldStartStateProducesRampUpRow() {
        OscillatorVolatilityIndicatorCalculator.State state =
                OscillatorVolatilityIndicatorCalculator.newState();
        OscillatorVolatilityIndicators out =
                OscillatorVolatilityIndicatorCalculator.append(state, bar(D0, 10, 12, 9, 10));
        assertThat(out.macdDif()).isEqualTo(0.0);
        assertThat(out.macdDea()).isEqualTo(0.0);
        assertThat(out.macdHist()).isEqualTo(0.0);
        assertThat(out.rsi6()).isEqualTo(0.0);
        assertThat(out.atr14()).isEqualTo(3.0);
        assertThat(out.bollUpper()).isNull();
        assertThat(out.bollLower()).isNull();
        assertThat(out.kdjK()).isNull();
        assertThat(out.kdjD()).isNull();
        assertThat(out.kdjJ()).isNull();
    }

    @Test
    void conveniencePathAppliesHaltFilterAndForwardAdjustmentBeforeIndicators() {
        // raw close 全 10；除权事件 D1（exFactor 2）→ 前复权 D0 = 原价×1/2
        KlineRow halted = new KlineRow("600000.SH", D0.plusDays(3), 0, 0, 0, 10, 0.0, 0.0);
        List<KlineRow> raw = List.of(
                bar(D0, 10, 12, 10, 10),
                bar(D0.plusDays(1), 10, 12, 10, 10),
                bar(D0.plusDays(2), 10, 12, 10, 10),
                halted);
        List<AdjustmentFactor> factors = List.of(
                new AdjustmentFactor("600000.SH", D0.plusDays(1), 2.0));

        List<OscillatorVolatilityIndicators> out =
                OscillatorVolatilityIndicatorCalculator.compute(raw, factors);

        // 停牌行被剔除：只剩 3 行；指标在复权价上计算（D0 复权 high=6/low=5 → atr = 1）
        assertThat(out).hasSize(3);
        assertThat(out.get(0).atr14()).isEqualTo(1.0);
        // D1（未复权）：TR = max(2, |12−5|=7, |10−5|=5) = 7 → atr = 7/14 + 1·13/14
        assertThat(out.get(1).atr14()).isCloseTo(1.0 / 14.0 * 7.0 + (1 - 1.0 / 14.0) * 1.0,
                within(1e-12));
    }

    @Test
    void computeWithMultipleSymbolsGroupsIndependently() {
        List<KlineRow> raw = List.of(
                flat0("600000.SH", 0, 10), flat0("600000.SH", 1, 11),
                flat0("000001.SZ", 0, 100), flat0("000001.SZ", 1, 101));
        List<OscillatorVolatilityIndicators> out =
                OscillatorVolatilityIndicatorCalculator.compute(raw, List.of());
        assertThat(out).hasSize(4);
        // 两组各自冷启动：第二组首行 macd_dif = 0、kdj null（窗口未满）
        assertThat(out.get(2).macdDif()).isEqualTo(0.0);
        assertThat(out.get(2).kdjK()).isNull();
        assertThat(out.get(3).kdjK()).isNull();
    }

    @Test
    void emptyInputYieldsEmptyOutput() {
        assertThat(OscillatorVolatilityIndicatorCalculator.compute(List.<KlineRow>of())).isEmpty();
        assertThat(OscillatorVolatilityIndicatorCalculator.compute(List.of(), List.of())).isEmpty();
    }

    private static KlineRow flat0(String symbol, int dayOffset, double close) {
        return new KlineRow(symbol, D0.plusDays(dayOffset), close, close, close, close, 1.0, 1.0);
    }
}
