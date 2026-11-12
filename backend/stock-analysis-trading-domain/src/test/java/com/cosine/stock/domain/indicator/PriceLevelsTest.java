package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * {@link PriceLevels} 数值口径：上游 levels.py 逐段移植的回归锚——
 * 枢轴点公式、布林带（ddof=1）、ATR（EWM alpha=1/14, adjust=False、
 * 首 TR=high−low）、筹码 sr 的 strong/medium 数量、series 缺口前段为 null。
 */
class PriceLevelsTest {

    /** 匀速爬升的合成日K：close 从 10.0 每日 +0.1，high=close+0.2，low=close−0.2。 */
    private static List<EnrichedRow> rising(int n) {
        List<EnrichedRow> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 1, 5);
        for (int i = 0; i < n; i++) {
            double c = 10.0 + i * 0.1;
            KlineRow raw = new KlineRow("000001.SZ", d, c - 0.05, c + 0.2, c - 0.2, c,
                    1_000_000.0, 10_000_000.0);
            rows.add(EnrichedRow.builder(raw, raw).turnoverRate(1.0).build());
            d = d.plusDays(1);
        }
        return rows;
    }

    @Test
    void pivotPointsFollowClassicFormula() {
        // 单根 H=12 L=10 C=11 → P=11, R1=12, S1=10, R2=12, S2=10, R3=13, S3=9
        List<EnrichedRow> rows = rising(30);
        // 用确定窗口：直接构造三行验证公式，先跑全量确认 pivot 组非空
        PriceLevels.Result full = PriceLevels.compute(rising(120));
        List<Map<String, Object>> pivots = full.levels().get("pivot");
        assertThat(pivots).hasSize(7);
        // 最后一根：close=21.9? rising(120) 尾 close=10+119*0.1=21.9, H=22.1, L=21.7
        double h = 22.1, l = 21.7, c = 21.9;
        double p = (h + l + c) / 3;
        Map<String, Object> pPoint = pivots.get(0);
        assertThat((Double) pPoint.get("value")).isCloseTo(p, within(0.011));
        assertThat(pPoint.get("side")).isEqualTo("neutral");
        assertThat(pPoint.get("strength")).isEqualTo("strong");
        assertThat(pPoint.get("rank")).isEqualTo(0);
        // R1 = 2p − l；S1 = 2p − h（rank=1，resistance/support 各一）
        double r1 = 2 * p - l, s1 = 2 * p - h;
        assertThat((Double) pivots.get(1).get("value")).isCloseTo(r1, within(0.011));
        assertThat(pivots.get(1).get("side")).isEqualTo("resistance");
        assertThat((Double) pivots.get(4).get("value")).isCloseTo(s1, within(0.011));
        assertThat(pivots.get(4).get("side")).isEqualTo("support");
    }

    @Test
    void bollChannelCollapsesOnZeroVariance() {
        // 恒价 20.0×25 根：σ=0 → upper=lower=mid=close
        List<EnrichedRow> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 1, 5);
        for (int i = 0; i < 25; i++) {
            KlineRow raw = new KlineRow("000001.SZ", d, 20.0, 20.0, 20.0, 20.0,
                    1_000.0, 20_000.0);
            rows.add(EnrichedRow.builder(raw, raw).turnoverRate(1.0).build());
            d = d.plusDays(1);
        }
        PriceLevels.Result r = PriceLevels.compute(rows);
        List<Map<String, Object>> boll = r.levels().get("boll");
        assertThat(boll).hasSize(3);
        for (Map<String, Object> pt : boll) {
            assertThat((Double) pt.get("value")).isCloseTo(20.0, within(0.005));
        }
        // series boll 三条线满长且全 20（20 根窗口后无 null——首 19 根 null）
        Map<?, ?> sb = (Map<?, ?>) r.series().get("boll");
        List<?> mid = (List<?>) sb.get("mid");
        assertThat(mid).hasSize(25);
        assertThat(mid.get(18)).isNull();
        assertThat((Double) mid.get(19)).isCloseTo(20.0, within(0.005));
    }

    @Test
    void atrIsEwmOfTrueRangeAlphaOneOver14() {
        // 29 根爬升 TR 恒 0.4（=h−l），末根宽幅 TR=14 →
        // EWM(alpha=1/14, adjust=False)：ewm = 0.4×13/14 + 14/14 = 0.371428…+1
        List<EnrichedRow> rows = new ArrayList<>(rising(29));
        KlineRow wide = new KlineRow("000001.SZ", LocalDate.of(2026, 3, 1),
                12.8, 26.8, 12.8, 13.0, 1_000_000.0, 10_000_000.0);
        rows.add(EnrichedRow.builder(wide, wide).turnoverRate(1.0).build());
        PriceLevels.Result r = PriceLevels.compute(rows);
        double ewm = 0.4 * 13 / 14 + 14.0 / 14;
        List<Map<String, Object>> atrStop = r.levels().get("atr_stop");
        assertThat(atrStop).hasSize(4);
        // +2 轨 = 末根 close + 2×ATR
        assertThat((Double) atrStop.get(0).get("value")).isCloseTo(13.0 + 2 * ewm, within(0.005));
        assertThat((Double) atrStop.get(3).get("value")).isCloseTo(13.0 - 2 * ewm, within(0.005));
        // series.atr.stop_loss 首值 = close0 − 2×TR0（TR0 = high−low = 0.4）
        Map<?, ?> sa = (Map<?, ?>) r.series().get("atr");
        List<?> stop = (List<?>) sa.get("stop_loss");
        assertThat((Double) stop.get(0)).isCloseTo(10.0 - 0.8, within(0.005));
        // 末值 = 13.0 − 2×ewm
        assertThat((Double) stop.get(29)).isCloseTo(13.0 - 2 * ewm, within(0.005));
    }

    @Test
    void srProducesPocPlusAtMostTwoMedium() {
        PriceLevels.Result r = PriceLevels.compute(rising(120));
        List<Map<String, Object>> sr = r.levels().get("sr");
        // 换手率恒 1% → 老筹码慢衰减、新筹码堆积在爬升区间：POC strong + ≤2 medium
        assertThat(sr).isNotEmpty();
        assertThat(sr.get(0).get("label")).isEqualTo("成交密集区(POC)");
        assertThat(sr.get(0).get("strength")).isEqualTo("strong");
        assertThat(sr.size()).isLessThanOrEqualTo(3);
        for (int i = 1; i < sr.size(); i++) {
            assertThat(sr.get(i).get("strength")).isEqualTo("medium");
        }
    }

    @Test
    void shortSeriesGivesEmptySrButKeepsPivot() {
        PriceLevels.Result r = PriceLevels.compute(rising(15));
        assertThat(r.levels().get("sr")).isEmpty();
        assertThat(r.levels().get("pivot")).hasSize(7);
        assertThat(r.close()).isCloseTo(11.4, within(0.005));
        assertThat(r.summary()).contains("当前价");
    }

    @Test
    void roundNumbersKeepDistanceFloorAndTrimLabels() {
        // close 8.0 → 步长 0.5，±10% 窗口，距现价 ≥1% 才收
        List<EnrichedRow> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 1, 5);
        for (int i = 0; i < 30; i++) {
            KlineRow raw = new KlineRow("000001.SZ", d, 8.0, 8.0, 8.0, 8.0,
                    1_000.0, 8_000.0);
            rows.add(EnrichedRow.builder(raw, raw).turnoverRate(1.0).build());
            d = d.plusDays(1);
        }
        PriceLevels.Result r = PriceLevels.compute(rows);
        List<Map<String, Object>> round = r.levels().get("round");
        assertThat(round).isNotEmpty();
        assertThat(round.size()).isLessThanOrEqualTo(8);
        double px = 8.0;
        for (Map<String, Object> pt : round) {
            double v = (Double) pt.get("value");
            assertThat(Math.abs(v - px) / px).isGreaterThanOrEqualTo(0.01);
            assertThat(String.valueOf(pt.get("label"))).startsWith("整数关口 ");
            // %g 风格标签：7.5 不是 7.50
            assertThat(String.valueOf(pt.get("label"))).doesNotContain("0.50");
        }
    }

    @Test
    void degenerateRowsNeverProduceNonFiniteValues() {
        // 全 0 坏行混入：不抛异常、levels 值全部有限为正（上游 _ok 同语义）
        List<EnrichedRow> rows = new ArrayList<>(rising(30));
        KlineRow bad = new KlineRow("000001.SZ", LocalDate.of(2026, 2, 20),
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        rows.add(EnrichedRow.builder(bad, bad).build());
        PriceLevels.Result r = PriceLevels.compute(rows);
        for (List<Map<String, Object>> pts : r.levels().values()) {
            for (Map<String, Object> pt : pts) {
                double v = (Double) pt.get("value");
                assertThat(Double.isFinite(v)).isTrue();
            }
        }
    }
}
