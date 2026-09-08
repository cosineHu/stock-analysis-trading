package com.cosine.stock.domain.monitor;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 异动检测领域纯单元（票 M3-06）——另含 S4 对拍：TSP
 * tests/test_abnormal_moves.py 输入-期望向量静态移植逐例断言
 * （board_of/is_st/板块规则表/窗口接近度/负向更严/状态分界；
 * 无基准指数扣减为本仓声明近似，对拍向量按裸动量口径回放）。
 */
class AbnormalMovesTest {

    // ------------------------------------------------- S4：board_of / is_st / 规则表

    @Test
    void tspBoardAndStVectors() {
        assertThat(AbnormalMoves.boardOf("600000.SH")).isEqualTo("主板");
        assertThat(AbnormalMoves.boardOf("000001.SZ")).isEqualTo("主板");
        assertThat(AbnormalMoves.boardOf("301123.SZ")).isEqualTo("创业板");
        assertThat(AbnormalMoves.boardOf("688123.SH")).isEqualTo("科创板");
        assertThat(AbnormalMoves.boardOf("920001.BJ")).isEqualTo("北交所");
        assertThat(AbnormalMoves.boardOf("430047.BJ")).isEqualTo("北交所");
        assertThat(AbnormalMoves.isStName("*ST 某某")).isTrue();
        assertThat(AbnormalMoves.isStName("正常股")).isFalse();
    }

    @Test
    void tspRuleTableVectors() {
        // 主板: 3日对称 ±20%; 严重异动负向更严: 10日 +100%/-50%, 30日 +200%/-70%
        double[][] main = AbnormalMoves.thresholdsFor("600000.SH");
        assertThat(main[0]).containsExactly(0.20, 0.20);
        assertThat(main[1]).containsExactly(1.00, 0.50);
        assertThat(main[2]).containsExactly(2.00, 0.70);
        // 2026-07-06 起主板风险警示股票与普通股票同标准（ST 仅展示标记，本仓无差异面）
        // 创业板/科创板 20% 涨跌幅板块: 3日 ±30%; 北交所 30% 板块: 3日 ±40%
        assertThat(AbnormalMoves.thresholdsFor("301123.SZ")[0]).containsExactly(0.30, 0.30);
        assertThat(AbnormalMoves.thresholdsFor("688123.SH")[0]).containsExactly(0.30, 0.30);
        assertThat(AbnormalMoves.thresholdsFor("920001.BJ")[0]).containsExactly(0.40, 0.40);
        // 10/30 日严重异动各板块一致
        for (String symbol : List.of("600000.SH", "301123.SZ", "920001.BJ")) {
            double[][] table = AbnormalMoves.thresholdsFor(symbol);
            assertThat(table[1]).containsExactly(1.00, 0.50);
            assertThat(table[2]).containsExactly(2.00, 0.70);
        }
    }

    // ------------------------------------------------- S4：窗口接近度/状态

    @Test
    void tspOverviewClosenessVectors() {
        // test_build_overview_closeness_and_status 三标的向量（裸动量口径，无基准叠加）
        AbnormalMoves.WindowStat a3 = AbnormalMoves.windowStat("3d", 0.19, 0.20, 0.20);
        assertThat(a3.closeness()).isCloseTo(0.95, within(1e-9));
        assertThat(AbnormalMoves.statusOf(a3.closeness())).isEqualTo("edge");

        AbnormalMoves.WindowStat b30 = AbnormalMoves.windowStat("30d", 2.10, 2.00, 0.70);
        assertThat(b30.closeness()).isCloseTo(1.05, within(1e-9));
        assertThat(AbnormalMoves.statusOf(b30.closeness())).isEqualTo("triggered");

        AbnormalMoves.WindowStat c3 = AbnormalMoves.windowStat("3d", 0.05, 0.20, 0.20);
        AbnormalMoves.WindowStat c10 = AbnormalMoves.windowStat("10d", 0.20, 1.00, 0.50);
        AbnormalMoves.WindowStat c30 = AbnormalMoves.windowStat("30d", 0.60, 2.00, 0.70);
        assertThat(c3.closeness()).isCloseTo(0.25, within(1e-9));
        assertThat(c10.closeness()).isCloseTo(0.20, within(1e-9));
        assertThat(c30.closeness()).isCloseTo(0.30, within(1e-9));
        // 全部 < 0.5 接近度阈值（规则阈值门语义）
        assertThat(c3.closeness()).isLessThan(0.5);
        assertThat(c10.closeness()).isLessThan(0.5);
        assertThat(c30.closeness()).isLessThan(0.5);
    }

    @Test
    void tspNegativeSideStricterThresholdVectors() {
        // test_build_overview_negative_side_stricter_threshold：负偏离用更严负向阈值
        AbnormalMoves.WindowStat down10 = AbnormalMoves.windowStat("10d", -0.55, 1.00, 0.50);
        assertThat(down10.threshold()).isEqualTo(0.50);
        assertThat(down10.closeness()).isCloseTo(1.1, within(1e-9));
        assertThat(AbnormalMoves.statusOf(down10.closeness())).isEqualTo("triggered");

        AbnormalMoves.WindowStat down30 = AbnormalMoves.windowStat("30d", -0.75, 2.00, 0.70);
        assertThat(down30.threshold()).isEqualTo(0.70);
        assertThat(down30.closeness()).isCloseTo(0.75 / 0.7, within(1e-9));
        assertThat(AbnormalMoves.statusOf(down30.closeness())).isEqualTo("triggered");

        // 正向阈值不变（正偏离用例 + TSP 规则表断言已覆盖）
        assertThat(AbnormalMoves.windowStat("10d", 0.99, 1.00, 0.50).threshold()).isEqualTo(1.00);
    }

    @Test
    void statusBoundariesMirrorTsp() {
        assertThat(AbnormalMoves.statusOf(1.0)).isEqualTo("triggered");
        assertThat(AbnormalMoves.statusOf(0.99)).isEqualTo("edge");
        assertThat(AbnormalMoves.statusOf(0.7)).isEqualTo("edge");
        assertThat(AbnormalMoves.statusOf(0.69)).isEqualTo("watch");
    }

    // ------------------------------------------------- 日频窗口族（closes → windows）

    @Test
    void dailyWindowsComputesMomentumPerWindow() {
        // 主板 4 日收盘 10..13 → 3d 动量 13/10-1 = 0.30 → 0.30/0.2 = 1.5 triggered
        double[] closes = {10, 11, 12, 13};
        var windows = AbnormalMoves.dailyWindows(closes, "600000.SH");
        assertThat(windows).containsOnlyKeys("3d");
        AbnormalMoves.WindowStat stat = windows.get("3d");
        assertThat(stat.value()).isCloseTo(0.30, within(1e-12));
        assertThat(stat.closeness()).isCloseTo(1.5, within(1e-12));
        assertThat(AbnormalMoves.statusOf(stat.closeness())).isEqualTo("triggered");
    }

    @Test
    void dailyWindowsSkipsInsufficientHistory() {
        // closes ≤ 窗口天数 → 该窗口不产出（10d/30d 需 11/31 根）
        assertThat(AbnormalMoves.dailyWindows(new double[] {10, 11}, "600000.SH")).isEmpty();
        var windows = AbnormalMoves.dailyWindows(new double[20], "600000.SH");
        assertThat(windows).isEmpty();
        assertThat(AbnormalMoves.dailyWindows(null, "600000.SH")).isEmpty();
    }

    @Test
    void invalidInputsFailClosed() {
        // 价格非法（≤0/NaN）→ 动量 NaN → 窗口不产出（不补零不臆造）
        assertThat(AbnormalMoves.momentum(13.0, 0)).isNaN();
        assertThat(AbnormalMoves.momentum(-1, 10)).isNaN();
        assertThat(AbnormalMoves.momentum(Double.NaN, 10)).isNaN();
        assertThat(AbnormalMoves.windowStat("3d", null, 0.2, 0.2)).isNull();
        assertThat(AbnormalMoves.windowStat("3d", Double.NaN, 0.2, 0.2)).isNull();
        // threshold ≤ 0（防御性）→ closeness 0
        assertThat(AbnormalMoves.windowStat("3d", 0.5, 0, 0).closeness()).isZero();
    }

    // ------------------------------------------------- 六类标签（盘中形态 + 日频锁板）

    @Test
    void intradayShapeSharpAndRapidVectors() {
        long base = 1_000_000L;
        // 急涨：30 分钟窗口首尾 +6%（≥5%）；第二步 10.2→10.6 = +3.92%（≥3% 且跨度 60s
        // ≤ 5min 速度窗）→ rapidRally 同时成立
        List<AbnormalMoves.PriceSample> sharpRise = List.of(
                new AbnormalMoves.PriceSample(base, 10.0),
                new AbnormalMoves.PriceSample(base + 60_000, 10.2),
                new AbnormalMoves.PriceSample(base + 120_000, 10.6));
        AbnormalMoves.IntradayShape shape = AbnormalMoves.intradayShape(sharpRise,
                AbnormalMoves.DEFAULT_INTRADAY_WINDOW_MS, AbnormalMoves.DEFAULT_RAPID_SPAN_MS,
                0.05, 0.03);
        assertThat(shape.sharpRise()).isTrue();
        assertThat(shape.rapidRally()).isTrue();
        assertThat(shape.sharpFall()).isFalse();
        assertThat(shape.rapidDecline()).isFalse();
    }

    @Test
    void intradayShapeRapidNeedsSmallSpan() {
        long base = 2_000_000L;
        // 大幅上涨但步长跨度 10 分钟 > 5 分钟速度窗 → 仅幅度成立（若够 5%）
        List<AbnormalMoves.PriceSample> slow = List.of(
                new AbnormalMoves.PriceSample(base, 10.0),
                new AbnormalMoves.PriceSample(base + 600_000, 10.6));
        AbnormalMoves.IntradayShape shape = AbnormalMoves.intradayShape(slow,
                AbnormalMoves.DEFAULT_INTRADAY_WINDOW_MS, AbnormalMoves.DEFAULT_RAPID_SPAN_MS,
                0.05, 0.03);
        assertThat(shape.sharpRise()).isTrue();
        assertThat(shape.rapidRally()).isFalse();   // 跨度超速度窗
        assertThat(shape.rapidDecline()).isFalse();
    }

    @Test
    void intradayShapeSharpFallAndRapidDecline() {
        long base = 3_000_000L;
        List<AbnormalMoves.PriceSample> fall = List.of(
                new AbnormalMoves.PriceSample(base, 10.0),
                new AbnormalMoves.PriceSample(base + 60_000, 9.6));
        AbnormalMoves.IntradayShape shape = AbnormalMoves.intradayShape(fall,
                AbnormalMoves.DEFAULT_INTRADAY_WINDOW_MS, AbnormalMoves.DEFAULT_RAPID_SPAN_MS,
                0.05, 0.03);
        assertThat(shape.sharpFall()).isFalse();   // -4% &lt; 5% 幅度阈
        assertThat(shape.rapidDecline()).isTrue(); // -4% ≥ 3% 速度阈
        assertThat(shape.sharpRise()).isFalse();
        assertThat(shape.rapidRally()).isFalse();
    }

    @Test
    void intradayShapeColdStartAndInvalidPrices() {
        assertThat(AbnormalMoves.intradayShape(List.of(),
                1_800_000L, 300_000L, 0.05, 0.03).sharpRise()).isFalse();
        assertThat(AbnormalMoves.intradayShape(null,
                1_800_000L, 300_000L, 0.05, 0.03).rapidRally()).isFalse();
        // 单样本 / 全非法价格 → 全 false
        List<AbnormalMoves.PriceSample> bad = List.of(
                new AbnormalMoves.PriceSample(1L, Double.NaN),
                new AbnormalMoves.PriceSample(2L, 0));
        AbnormalMoves.IntradayShape shape = AbnormalMoves.intradayShape(bad,
                1_800_000L, 300_000L, 0.05, 0.03);
        assertThat(shape.sharpRise()).isFalse();
        assertThat(shape.rapidDecline()).isFalse();
    }

    @Test
    void detectLabelsVocabularyAndOrder() {
        AbnormalMoves.IntradayShape all = new AbnormalMoves.IntradayShape(true, true, true, true);
        assertThat(AbnormalMoves.detectLabels(true, true, all)).containsExactly(
                "LIMIT_UP", "LIMIT_DOWN", "SHARP_RISE", "SHARP_FALL",
                "RAPID_RALLY", "RAPID_DECLINE");
        // 序列冷启动（shape 全 false）→ 仅日频标签
        AbnormalMoves.IntradayShape none = new AbnormalMoves.IntradayShape(false, false, false, false);
        assertThat(AbnormalMoves.detectLabels(true, false, none)).containsExactly("LIMIT_UP");
        assertThat(AbnormalMoves.detectLabels(false, false, none)).isEmpty();
        assertThat(AbnormalMoves.detectLabels(false, true, null)).containsExactly("LIMIT_DOWN");
    }
}
