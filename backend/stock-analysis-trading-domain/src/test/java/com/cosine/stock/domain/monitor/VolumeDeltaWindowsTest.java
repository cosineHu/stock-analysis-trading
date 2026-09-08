package com.cosine.stock.domain.monitor;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 轮询放量（volume_delta）窗口差分纯单元（票 M3-06）——另含 S4 对拍：TSP
 * tests/test_volume_delta_monitor.py 输入-期望向量静态移植逐例断言
 * （差分状态机：首轮/重置/跨日/开盘保护/非连续竞价；阈值命中与 metric 口径；
 * basic_filter 行级过滤；TSP 单轮差值 → 本仓窗口差值的映射差异已声明）。
 */
class VolumeDeltaWindowsTest {

    // ------------------------------------------------- S4：差分状态机

    @Test
    void tspDeltaComputedVector() {
        // test_delta_computed_and_prev_updated：S1 差值 (9500 手, 450 万元)
        VolumeDeltaWindows.Sample prev = new VolumeDeltaWindows.Sample(1_000_000L, 10_000, 5e6);
        VolumeDeltaWindows.Sample cur = new VolumeDeltaWindows.Sample(1_006_000L, 19_500, 9.5e6);
        VolumeDeltaWindows.TickDelta delta = VolumeDeltaWindows.onTick(
                prev, cur, true, true, false);
        assertThat(delta.present()).isTrue();
        assertThat(delta.volume()).isEqualTo(9500.0);
        assertThat(delta.amount()).isEqualTo(4.5e6);
    }

    @Test
    void tspFirstRoundNoDeltaVector() {
        // test_delta_computed_and_prev_updated 首轮：prev=null → 不产差值（prev 更新在调用方）
        VolumeDeltaWindows.TickDelta delta = VolumeDeltaWindows.onTick(null,
                new VolumeDeltaWindows.Sample(1_000_000L, 10_000, 5e6), true, true, false);
        assertThat(delta.present()).isFalse();
    }

    @Test
    void tspVolumeResetDroppedVector() {
        // test_delta_computed_and_prev_updated：S2 volume cur < prev（重置）→ 丢弃
        VolumeDeltaWindows.TickDelta delta = VolumeDeltaWindows.onTick(
                new VolumeDeltaWindows.Sample(1_000_000L, 500, 1e6),
                new VolumeDeltaWindows.Sample(1_006_000L, 400, 2e6), true, true, false);
        assertThat(delta.present()).isFalse();
    }

    @Test
    void tspCrossDayResetVector() {
        // test_delta_cross_day_reset：跨日 → 不产差值（prev 照常更新为 cur）
        VolumeDeltaWindows.TickDelta delta = VolumeDeltaWindows.onTick(
                new VolumeDeltaWindows.Sample(1_000L, 10_000, null),
                new VolumeDeltaWindows.Sample(2_000L, 20_000, null), false, true, false);
        assertThat(delta.present()).isFalse();
    }

    @Test
    void tspOpenProtectionVector() {
        // test_delta_open_protection：9:29 的 prev → 9:31 本轮不触发（守卫位由引擎编排）
        VolumeDeltaWindows.TickDelta guarded = VolumeDeltaWindows.onTick(
                new VolumeDeltaWindows.Sample(1_000_000L - 60_000, 10_000, null),
                new VolumeDeltaWindows.Sample(1_000_000L + 60_000, 99_999, null),
                true, true, true);
        assertThat(guarded.present()).isFalse();
        // 之后一轮 prev 已在时段内 → 恢复计算
        VolumeDeltaWindows.TickDelta next = VolumeDeltaWindows.onTick(
                new VolumeDeltaWindows.Sample(1_000_000L + 60_000, 99_999, null),
                new VolumeDeltaWindows.Sample(1_000_000L + 66_000, 109_999, null),
                true, true, false);
        assertThat(next.present()).isTrue();
        assertThat(next.volume()).isEqualTo(10_000.0);
    }

    @Test
    void tspNotContinuousTradingVector() {
        // test_delta_not_continuous_trading：午休不产差值（prev 更新在调用方恒成立）
        VolumeDeltaWindows.TickDelta delta = VolumeDeltaWindows.onTick(
                new VolumeDeltaWindows.Sample(1_000L, 10_000, null),
                new VolumeDeltaWindows.Sample(7_000L, 99_999, null), true, false, false);
        assertThat(delta.present()).isFalse();
    }

    @Test
    void volumeAmountMismatchSkipsAmountOnly() {
        // 任一侧 amount 缺失 → 量差值照常、额差值 null（不补零）
        VolumeDeltaWindows.TickDelta delta = VolumeDeltaWindows.onTick(
                new VolumeDeltaWindows.Sample(1L, 100, null),
                new VolumeDeltaWindows.Sample(2L, 200, 5e6), true, true, false);
        assertThat(delta.volume()).isEqualTo(100.0);
        assertThat(delta.amount()).isNull();
    }

    // ------------------------------------------------- 窗口和 / 序列修剪

    @Test
    void windowDeltaSumsWithinWindow() {
        long now = 10_000_000L;
        List<VolumeDeltaWindows.TimedDelta> deltas = List.of(
                new VolumeDeltaWindows.TimedDelta(now - 120_000, 100, 1e4),
                new VolumeDeltaWindows.TimedDelta(now - 61_000, 200, 2e4),
                new VolumeDeltaWindows.TimedDelta(now - 10_000, 300, 3e4));
        // 3 分钟窗：全部计入
        VolumeDeltaWindows.TickDelta w3 = VolumeDeltaWindows.windowDelta(deltas, now, 3);
        assertThat(w3.volume()).isEqualTo(600.0);
        assertThat(w3.amount()).isEqualTo(6e4);
        // 1 分钟窗：只计最后一条（边界 = ts > now − window 严格大于）
        VolumeDeltaWindows.TickDelta w1 = VolumeDeltaWindows.windowDelta(deltas, now, 1);
        assertThat(w1.volume()).isEqualTo(300.0);
        // 空/非法窗 → 冷启动 NONE
        assertThat(VolumeDeltaWindows.windowDelta(List.of(), now, 5).present()).isFalse();
        assertThat(VolumeDeltaWindows.windowDelta(deltas, now, 0).present()).isFalse();
        assertThat(VolumeDeltaWindows.windowDelta(null, now, 5).present()).isFalse();
    }

    @Test
    void windowDeltaAmountIncompleteIsSkipped() {
        long now = 10_000_000L;
        List<VolumeDeltaWindows.TimedDelta> deltas = List.of(
                new VolumeDeltaWindows.TimedDelta(now - 10_000, 100, 1e4),
                new VolumeDeltaWindows.TimedDelta(now - 5_000, 100, null));
        VolumeDeltaWindows.TickDelta delta = VolumeDeltaWindows.windowDelta(deltas, now, 1);
        assertThat(delta.volume()).isEqualTo(200.0);
        assertThat(delta.amount()).isNull();   // 任一差值缺额 → 额口径不成立
    }

    @Test
    void retainPrunesBeyondRetentionWindow() {
        long now = 20_000_000L;
        List<VolumeDeltaWindows.TimedDelta> deltas = List.of(
                new VolumeDeltaWindows.TimedDelta(now - 17 * 60_000L, 1, 1.0),
                new VolumeDeltaWindows.TimedDelta(now - 15 * 60_000L, 2, 2.0),
                new VolumeDeltaWindows.TimedDelta(now - 60_000L, 3, 3.0));
        List<VolumeDeltaWindows.TimedDelta> kept = VolumeDeltaWindows.retain(deltas, now);
        assertThat(kept).hasSize(2);   // 16 分钟保留窗：17 分钟前的出清
        assertThat(kept.stream().mapToDouble(VolumeDeltaWindows.TimedDelta::volume).sum())
                .isEqualTo(5.0);
    }

    // ------------------------------------------------- S4：basic_filter 行级过滤

    @Test
    void tspBasicFilterPriceAndAmountVectors() {
        // test_volume_delta_basic_filter_price_and_amount：价低/价高/额薄被滤，OK 通过
        Map<String, Object> filter = Map.of("price_min", 5.0, "price_max", 100.0,
                "amount_min", 1e8, "exclude_st", false);
        assertThat(VolumeDeltaWindows.passesBasicFilter(3.0, 5e8, "低价股", filter)).isFalse();
        assertThat(VolumeDeltaWindows.passesBasicFilter(200.0, 5e8, "高价股", filter)).isFalse();
        assertThat(VolumeDeltaWindows.passesBasicFilter(10.0, 5e7, "缩量股", filter)).isFalse();
        assertThat(VolumeDeltaWindows.passesBasicFilter(10.0, 5e8, "OK.SH", filter)).isTrue();
    }

    @Test
    void tspBasicFilterExcludeStVector() {
        // test_volume_delta_basic_filter_exclude_st：ST 名称被滤（大小写不敏感）
        Map<String, Object> filter = Map.of("exclude_st", true);
        assertThat(VolumeDeltaWindows.passesBasicFilter(10.0, null, "平安银行", filter)).isTrue();
        assertThat(VolumeDeltaWindows.passesBasicFilter(10.0, null, "ST 某某", filter)).isFalse();
        assertThat(VolumeDeltaWindows.passesBasicFilter(10.0, null, "*ST 某某", filter)).isFalse();
    }

    @Test
    void missingSourceFieldFailsClosedPerSymbol() {
        // price/amount 过滤项源字段缺失 → 该标的滤出（polars null 比较恒 false 同构）
        Map<String, Object> filter = Map.of("price_min", 5.0, "amount_min", 1e8);
        assertThat(VolumeDeltaWindows.passesBasicFilter(null, 5e8, "x", filter)).isFalse();
        assertThat(VolumeDeltaWindows.passesBasicFilter(10.0, null, "x", filter)).isFalse();
        // 市值/股本类项本仓整体不可评估（声明：按 TSP「字段缺失该项跳过」略过）
        assertThat(VolumeDeltaWindows.passesBasicFilter(10.0, 5e8, "x",
                Map.of("market_cap_min", 10e8))).isTrue();
        // 空过滤 = 全通过
        assertThat(VolumeDeltaWindows.passesBasicFilter(null, null, null, Map.of())).isTrue();
    }

    // ------------------------------------------------- 窗口集契约

    @Test
    void supportedWindowsMirrorContract() {
        // 工单契约：1/3/5/10/15 分钟窗口
        assertThat(VolumeDeltaWindows.WINDOW_MINUTES).containsExactly(1, 3, 5, 10, 15);
    }
}
