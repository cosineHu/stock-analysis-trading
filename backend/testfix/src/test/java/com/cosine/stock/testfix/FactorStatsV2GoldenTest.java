package com.cosine.stock.testfix;

import com.cosine.stock.domain.factor.FactorStatsV2;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票 M4-07 实逻辑 golden：metrics_v2 统计（{@link FactorStatsV2}）对拍 vendored
 * TSP {@code app/backtest/stats_v2.py} 真跑固定向量（stats-v2-golden.json，
 * 生成脚本 {@code scripts/testfix/generate_factor_backtest_golden.py}，
 * baseline e9359c4fa77e）。逐函数：Newey-West HAC t（lag 1/3/5 + AR(0.9) 强
 * 自相关 + 样本不足/零方差 null 面）、naive t、正态双侧 p、Acklam ppf（含
 * 两端分支点 0.02425）、EM、DSR-PSR（偏度/峰度/EM 校正 + 退化 null 面）、
 * BH-FDR q（Wikipedia 经典例 + 乱序 + null 透传 + 批量混排）。
 * 数值相对容差 1e-9、null 语义精确。
 */
class FactorStatsV2GoldenTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double TOLERANCE = 1e-9;
    private static final double ABS_FLOOR = 1e-12;

    static JsonNode golden;

    @BeforeAll
    static void load() throws Exception {
        golden = JSON.readTree(
                FactorStatsV2GoldenTest.class.getResource("/factors/stats-v2-golden.json"));
    }

    @Test
    void neweyWestMatchesTsp() {
        for (JsonNode c : golden.path("newey_west")) {
            double[] values = doubles(c.path("values"));
            int lag = c.path("lag").asInt();
            FactorStatsV2.NewyWest nw = FactorStatsV2.neweyWestT(values, lag);
            assertThat(nw).as("lag=%d 非空", lag).isNotNull();
            mismatched("nw lag" + lag + ".t", c.path("t"), nw.tStat());
            mismatched("nw lag" + lag + ".mean", c.path("mean"), nw.mean());
            mismatched("nw lag" + lag + ".se", c.path("se"), nw.se());
        }
    }

    @Test
    void neweyWestInsufficientSamplesAreNull() {
        for (JsonNode c : golden.path("newey_west_insufficient")) {
            double[] values = doubles(c.path("values"));
            assertThat(FactorStatsV2.neweyWestT(values, c.path("lag").asInt()))
                    .as("样本不足 fail-closed: %s", c.path("values"))
                    .isNull();
        }
    }

    @Test
    void naiveTMatchesTsp() {
        JsonNode naive = golden.path("naive_t");
        mismatched("naive.ic_series", naive.path("ic_series"),
                FactorStatsV2.naiveT(doubles(golden.path("newey_west").get(0).path("values"))));
        mismatched("naive.ar_series", naive.path("ar_series"),
                FactorStatsV2.naiveT(doubles(golden.path("newey_west").get(3).path("values"))));
        assertThat(naive.path("two_points").isNull()).isTrue();
        assertThat(FactorStatsV2.naiveT(new double[]{0.1, 0.2})).isNull();
        assertThat(naive.path("zero_var").isNull()).isTrue();
        assertThat(FactorStatsV2.naiveT(new double[]{1.0, 1.0, 1.0})).isNull();
    }

    @Test
    void normalTwoSidedPMatchesTsp() {
        JsonNode p = golden.path("normal_two_sided_p");
        mismatched("p.t_1_96", p.path("t_1_96"), FactorStatsV2.normalTwoSidedP(1.959964));
        mismatched("p.t_0", p.path("t_0"), FactorStatsV2.normalTwoSidedP(0.0));
        mismatched("p.t_neg_2_5", p.path("t_neg_2_5"), FactorStatsV2.normalTwoSidedP(-2.5));
    }

    @Test
    void normalPpfMatchesTsp() {
        JsonNode ppf = golden.path("normal_ppf");
        mismatched("ppf.0.975", ppf.path("p_0.975"), FactorStatsV2.normalPpf(0.975));
        mismatched("ppf.0.5", ppf.path("p_0.5"), FactorStatsV2.normalPpf(0.5));
        mismatched("ppf.0.001", ppf.path("p_0.001"), FactorStatsV2.normalPpf(0.001));
        mismatched("ppf.0.999", ppf.path("p_0.999"), FactorStatsV2.normalPpf(0.999));
        mismatched("ppf.0.02425", ppf.path("p_0.02425"), FactorStatsV2.normalPpf(0.02425));
        mismatched("ppf.0.97575", ppf.path("p_0.97575"), FactorStatsV2.normalPpf(1 - 0.02425));
        assertThatThrownBy(() -> FactorStatsV2.normalPpf(0.0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void expectedMaxSharpeMatchesTsp() {
        JsonNode em = golden.path("expected_max_sharpe");
        mismatched("em.n10", em.path("n10_v04"), FactorStatsV2.expectedMaxSharpe(10, 0.04));
        mismatched("em.n100", em.path("n100_v04"), FactorStatsV2.expectedMaxSharpe(100, 0.04));
        assertThat(em.path("n1_v04").asDouble()).isEqualTo(0.0);
        assertThat(em.path("n10_v0").asDouble()).isEqualTo(0.0);
        assertThat(FactorStatsV2.expectedMaxSharpe(1, 0.04)).isEqualTo(0.0);
        assertThat(FactorStatsV2.expectedMaxSharpe(10, 0.0)).isEqualTo(0.0);
    }

    @Test
    void deflatedSharpePsrMatchesTsp() {
        JsonNode dsr = golden.path("deflated_sharpe_psr");
        mismatched("dsr.plain", dsr.path("plain"),
                FactorStatsV2.deflatedSharpePsr(0.1, 2500, 0.0, 3.0, 0.0));
        mismatched("dsr.kurtosis10", dsr.path("kurtosis10"),
                FactorStatsV2.deflatedSharpePsr(0.1, 2500, 0.0, 10.0, 0.0));
        mismatched("dsr.em008", dsr.path("em008"),
                FactorStatsV2.deflatedSharpePsr(0.1, 2500, 0.0, 3.0, 0.08));
        mismatched("dsr.skew_neg", dsr.path("skew_neg"),
                FactorStatsV2.deflatedSharpePsr(-0.2, 500, -1.2, 5.0, 0.05));
        mismatched("dsr.defaults", dsr.path("defaults"),
                FactorStatsV2.deflatedSharpePsr(0.05, 120, null, null, 0.0));
        assertThat(dsr.path("too_few").isNull()).isTrue();
        assertThat(FactorStatsV2.deflatedSharpePsr(0.1, 3, null, null, 0.0)).isNull();
        // 「退化」用例实为高斜度大夏普（分母 1-2·10+39/4·100=956>0）—— golden 有值
        mismatched("dsr.degenerate", dsr.path("degenerate"),
                FactorStatsV2.deflatedSharpePsr(10.0, 100, 2.0, 40.0, 0.0));
        // 真退化（分母 ≤ 0）null
        assertThat(FactorStatsV2.deflatedSharpePsr(0.1, 100, 20.0, 1.0, 0.0)).isNull();
    }

    @Test
    void bhFdrMatchesTsp() {
        JsonNode bh = golden.path("bh_fdr");
        assertQ("bh.wiki", bh.path("wiki"), FactorStatsV2.bhFdrQvalues(listOf(0.001, 0.008, 0.039, 0.041, 0.042)));
        assertQ("bh.shuffled", bh.path("shuffled"), FactorStatsV2.bhFdrQvalues(listOf(0.042, 0.001, 0.039)));
        assertQ("bh.none_pass", bh.path("none_pass"),
                FactorStatsV2.bhFdrQvalues(listOfBoxed(new Double[]{null, 0.05})));
        assertQ("bh.all_none", bh.path("all_none"),
                FactorStatsV2.bhFdrQvalues(listOfBoxed(new Double[]{null, null})));
        assertQ("bh.batch_like", bh.path("batch_like"), FactorStatsV2.bhFdrQvalues(
                listOfBoxed(new Double[]{0.003, null, 0.42, 0.012, 0.31, null, 0.0005})));
    }

    // ── 比对小工具 ───────────────────────────────────────────────────────

    private static void assertQ(String key, JsonNode expected, List<Double> actual) {
        assertThat(actual).hasSize(expected.size());
        for (int i = 0; i < actual.size(); i++) {
            mismatched(key + "[" + i + "]", expected.get(i), actual.get(i));
        }
    }

    private static void mismatched(String key, JsonNode expected, Double actual) {
        Double e = expected == null || expected.isNull() ? null : expected.asDouble();
        Double a = actual == null || Double.isNaN(actual) ? null : actual;
        if ((e == null) != (a == null)) {
            throw new AssertionError(key + ": null 语义不等价 (expected=" + e + ", actual=" + a + ")");
        }
        if (e == null) {
            return;
        }
        boolean ok = Math.abs(e - a) <= ABS_FLOOR
                || Math.abs(e - a) / Math.max(Math.abs(e), Math.abs(a)) <= TOLERANCE;
        assertThat(ok).as("%s: expected=%s, actual=%s", key, e, a).isTrue();
    }

    private static double[] doubles(JsonNode array) {
        double[] out = new double[array.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = array.get(i).asDouble();
        }
        return out;
    }

    private static List<Double> listOf(double... values) {
        List<Double> out = new ArrayList<>();
        for (double v : values) {
            out.add(v);
        }
        return out;
    }

    private static List<Double> listOfBoxed(Double... values) {
        List<Double> out = new ArrayList<>();
        for (Double v : values) {
            out.add(v);
        }
        return out;
    }
}
