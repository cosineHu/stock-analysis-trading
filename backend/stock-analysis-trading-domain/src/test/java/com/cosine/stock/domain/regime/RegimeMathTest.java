package com.cosine.stock.domain.regime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 市场环境评分引擎 golden（上游 regime_builder.py + market_phase.py 直移）：
 * 线性归一（钳制/中性 50）、4 维子分加权综合分（手算 golden）、五档状态边界、
 * 梯队整理（完整度/晋级率小样本 null）、EMA 平滑（前向沿用/回填/全缺失），
 * 六相规则判定（高潮/主升/冰点优先于退潮/启动）+ 大盘弱档否决 + 连续 2 日
 * 确认切换 + 单日毛刺不切换。
 */
class RegimeMathTest {

    // ── score 线性归一 ──

    @Test
    void scoreMapsLinearlyAndClamps() {
        assertThat(RegimeMath.score(21, 21, 75)).isZero();
        assertThat(RegimeMath.score(75, 21, 75)).isEqualTo(100.0);
        assertThat(RegimeMath.score(48, 21, 75)).isEqualTo(50.0);
        assertThat(RegimeMath.score(0, 21, 75)).isZero();           // 下界钳制
        assertThat(RegimeMath.score(100, 21, 75)).isEqualTo(100.0); // 上界钳制
    }

    @Test
    void scoreNeutralForDegenerateRangeAndNonFinite() {
        assertThat(RegimeMath.score(5, 10, 10)).isEqualTo(50.0);   // high<=low
        assertThat(RegimeMath.score(Double.NaN, 0, 100)).isEqualTo(50.0);
        assertThat(RegimeMath.score(Double.POSITIVE_INFINITY, 0, 100)).isEqualTo(50.0);
    }

    // ── 4 维子分 + 综合分（手算 golden） ──

    @Test
    void subScoresMatchHandComputedGolden() {
        RegimeMath.DailyMetrics metrics = new RegimeMath.DailyMetrics(
                60.0,   // up_pct
                0.005,  // avg_pct → 0.5%
                0.005,  // median_pct
                8.0,    // strong_up_pct
                2.0,    // strong_down_pct → diff=6
                60,     // limit_up
                0.65,   // seal_rate
                5,      // max_consecutive
                0.01,   // index_pct → 1%
                0.5);   // above_ma20_pct
        RegimeMath.SubScores sub = RegimeMath.computeSubScores(metrics);
        // profit: score(60,21,75)=72×0.45 + score(0.5,-1.2,1.3)=68×0.25 + 68×0.20
        //         + score(6,-13,14)=70×0.10 = 32.4+17+13.6+7 = 70.0
        assertThat(sub.profit()).isEqualTo(70.0, within(1e-9));
        // speculation: score(60,35,97)=40×0.30 + score(65,57,75)=44×0.40
        //              + score(5,4,9)=20×0.30 = 12+17.6+6 = 35.6
        assertThat(sub.speculation()).isEqualTo(35.6, within(1e-9));
        // resilience: 100 − score(strong_down=2,2,18)=0 → 100（大跌股占比贴下界）
        assertThat(sub.resilience()).isEqualTo(100.0, within(1e-9));
        // trend: score(1,-2.5,2.5)=70×0.50 + score(50,22,76)=52×0.50 = 35+26 = 61
        assertThat(sub.trend()).isEqualTo(61.0, within(1e-9));
        // composite: 70×0.35 + 35.6×0.25 + 100×0.20 + 61×0.20 = 65.6
        assertThat(sub.score()).isEqualTo(65.6, within(1e-9));
        // 五档：65.6 ∈ [55,70) → lean_strong
        RegimeMath.StateScore classified = RegimeMath.classifyState(metrics);
        assertThat(classified.state()).isEqualTo("lean_strong");
        assertThat(classified.score()).isEqualTo(66);
    }

    @Test
    void extremeBearishMetricsClassifyWeak() {
        RegimeMath.DailyMetrics metrics = new RegimeMath.DailyMetrics(
                0, -0.02, -0.02, 0, 30, 0, 0.0, 0, -0.03, 0.0);
        RegimeMath.StateScore classified = RegimeMath.classifyState(metrics);
        assertThat(classified.state()).isEqualTo("weak");
    }

    @Test
    void stateThresholdsAndLabelsMatchUpstream() {
        assertThat(RegimeMath.STATE_STRONG).isEqualTo(70);
        assertThat(RegimeMath.STATE_LEAN_STRONG).isEqualTo(55);
        assertThat(RegimeMath.STATE_RANGE).isEqualTo(45);
        assertThat(RegimeMath.STATE_LEAN_WEAK).isEqualTo(30);
        assertThat(RegimeMath.stateLabel("strong")).isEqualTo("强势");
        assertThat(RegimeMath.stateLabel("unknown")).isEqualTo("unknown");
    }

    @Test
    void distributionRowComputesPctWithRounding() {
        Map<String, Object> row = RegimeMath.distributionRow("range", 7, 30);
        assertThat(row.get("state")).isEqualTo("range");
        assertThat(row.get("label")).isEqualTo("震荡");
        assertThat(row.get("count")).isEqualTo(7L);
        assertThat(row.get("pct")).isEqualTo(23.3);   // 7/30×100 = 23.333 → 23.3
    }

    // ── 梯队整理 ──

    @Test
    void finalizeLadderComputesCompletenessAndPromo() {
        // height=4、rungs={2,3,4} 非空 3 档 → 3/3=1.0；promo 10/20 → 0.5
        MarketPhase.LadderRow row = MarketPhase.finalizeLadder(
                new MarketPhase.LadderCounts(30, 8, 4, 1, 3, 4, 20, 10));
        assertThat(row.ladderCompleteness()).isEqualTo(1.0);
        assertThat(row.promoRate()).isEqualTo(0.5);
        assertThat(row.firstBoard()).isEqualTo(30);
        // height<3 → 完整度 0
        MarketPhase.LadderRow shallow = MarketPhase.finalizeLadder(
                new MarketPhase.LadderCounts(10, 1, 0, 0, 1, 2, 0, 0));
        assertThat(shallow.ladderCompleteness()).isZero();
        // 晋级池 <10 → null（小样本噪声不造数）
        MarketPhase.LadderRow small = MarketPhase.finalizeLadder(
                new MarketPhase.LadderCounts(5, 2, 1, 0, 1, 3, 5, 3));
        assertThat(small.promoRate()).isNull();
    }

    // ── EMA 平滑 ──

    @Test
    void emaForwardFillsAndBackfills() {
        // α=1（极端便于手算）：[null,1,null,2] → ffill 后 [1,1,1,2]，开头回填首有效
        double[] out = MarketPhase.ema(new Double[]{null, 1.0, null, 2.0}, 1.0);
        assertThat(out).containsExactly(1.0, 1.0, 1.0, 2.0);
        // 全缺失 → 全 0
        assertThat(MarketPhase.ema(new Double[]{null, null}, 1.0))
                .containsExactly(0.0, 0.0);
    }

    @Test
    void emaDefaultAlphaBlends() {
        // α=1/3：cur=0 → 0 + (3−0)/3 = 1
        double[] out = MarketPhase.ema(new Double[]{0.0, 3.0});
        assertThat(out[1]).isEqualTo(1.0, within(1e-9));
    }

    // ── 六相规则判定 ──

    /** 便捷装配：全序列同值驱动 + 可覆盖单点。 */
    private static final double[] SEAL_HEALTHY = {0.7};

    private static String[] classify(int days, double height, double firstBoard, double ge2,
                                     Double promo, double[] seal, List<String> states) {
        double[] h = new double[days];
        double[] fb = new double[days];
        double[] g2 = new double[days];
        double[] sr = new double[days];
        Double[] pr = new Double[days];
        for (int i = 0; i < days; i++) {
            h[i] = height;
            fb[i] = firstBoard;
            g2[i] = ge2;
            sr[i] = seal.length == 1 ? seal[0] : seal[i];
            pr[i] = promo;
        }
        return MarketPhase.classifyPhaseSeries(states, h, fb, g2, pr, sr);
    }

    @Test
    void deadMarketClassifiesIce() {
        // 高度/宽度/首板同时贴地 → 冰点（promo 全 null → EMA 全 0 → 退潮双弱分支
        // 不先命中：ice 优先于 ebb）
        String[] labels = classify(5, 2.0, 10.0, 2.0, null, new double[]{0.3}, null);
        assertThat(labels).containsExactly("ice", "ice", "ice", "ice", "ice");
    }

    @Test
    void extremeBreadthClassifiesClimax() {
        String[] labels = classify(4, 9.0, 100.0, 60.0, 0.3, SEAL_HEALTHY, null);
        assertThat(labels).containsOnly("climax");
    }

    @Test
    void rallyRequiresHeightWidthPromoTogether() {
        String[] labels = classify(4, 8.0, 100.0, 16.0, 0.25, SEAL_HEALTHY, null);
        assertThat(labels).containsOnly("rally");
        // 高度够但晋级率不够 → 不判主升（回落 repair 兜底）
        String[] notRally = classify(4, 8.0, 100.0, 16.0, 0.10, SEAL_HEALTHY, null);
        assertThat(notRally).containsOnly("repair");
    }

    @Test
    void confirmDaysDelaySwitchAndSingleDayBlipIgnored() {
        // EMA α=1/3 阶跃响应数学：首个平滑日值 = target − (target−start)×(2/3)，
        // 过阈值需 target ≥ 3×threshold − 2×start。取 target：height 17（≥3×7−4）、
        // ge2 41（≥3×15−4）、promo 0.59（≥3×0.23−0.1（取 0.65 防浮点贴线））→ 首平滑日即过主升阈值。
        // 5 日冰点 + 主升：day5 原始判定即 rally 但 pending_run=1 → 标签仍 ice；
        // day6 pending_run=2 → 确认切换。
        double[] h = {2, 2, 2, 2, 2, 17, 17};
        double[] fb = {10, 10, 10, 10, 10, 10, 10};
        double[] g2 = {2, 2, 2, 2, 2, 41, 41};
        Double[] pr = {0.05, 0.05, 0.05, 0.05, 0.05, 0.65, 0.65};
        String[] labels = MarketPhase.classifyPhaseSeries(null, h, fb, g2, pr,
                new double[]{0.7, 0.7, 0.7, 0.7, 0.7, 0.7, 0.7});
        assertThat(labels).containsExactly("ice", "ice", "ice", "ice", "ice", "ice",
                "rally");
        // 单日毛刺：主升只出现 1 日 → 不切换（pending 1 < CONFIRM_DAYS=2）。
        // 末日 EMA 仍在衰减（未回落贴地位）→ raw 兜底「修复」：冰点连续性保持 6 日
        // 后毛刺撤回日的标签为 repair（EMA 衰减尾部），但主升从未生效——毛刺被
        // 持续性闸门挡住的核心断言 = 序列中无 rally
        double[] hBlip = {2, 2, 2, 2, 2, 17, 2, 2};
        double[] fbBlip = {10, 10, 10, 10, 10, 10, 10, 10};
        double[] g2Blip = {2, 2, 2, 2, 2, 41, 2, 2};
        Double[] prBlip = {0.05, 0.05, 0.05, 0.05, 0.05, 0.65, 0.05, 0.05};
        String[] blip = MarketPhase.classifyPhaseSeries(null, hBlip, fbBlip, g2Blip, prBlip,
                new double[]{0.7, 0.7, 0.7, 0.7, 0.7, 0.7, 0.7, 0.7});
        assertThat(blip).doesNotContain("rally", "climax", "ignite");
        assertThat(blip[0]).isEqualTo("ice");
        assertThat(blip[5]).isEqualTo("ice");   // 毛刺日 pending_run=1 → 仍标 ice
    }

    @Test
    void weakStateVetoesPositivePhases() {
        // 主升驱动齐备但五档 state=weak → 否决为修复
        String[] labels = classify(4, 8.0, 100.0, 16.0, 0.25, SEAL_HEALTHY,
                List.of("weak", "weak", "weak", "weak"));
        assertThat(labels).containsOnly("repair");
        // state 缺失 → 否决不启用
        String[] unlabeled = classify(4, 8.0, 100.0, 16.0, 0.25, SEAL_HEALTHY, null);
        assertThat(unlabeled).containsOnly("rally");
    }

    @Test
    void phaseLabelsMatchUpstream() {
        assertThat(MarketPhase.phaseLabel("ice")).isEqualTo("冰点");
        assertThat(MarketPhase.phaseLabel("rally")).isEqualTo("主升");
        assertThat(MarketPhase.phaseLabel("ebb")).isEqualTo("退潮");
        assertThat(MarketPhase.phaseLabel("nope")).isEqualTo("nope");
    }
}
