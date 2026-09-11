package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 振荡/波动族增量 vs 全量一致性不变量（票 M2-03，承票02 同型测试）：
 * 随机序列 × 随机切分点下，newState() 建态逐条 append 必须与 compute(all)
 * <b>逐位相等</b>（含 null 位置与 NaN 清洗位置）。
 *
 * <p>该不变量守护 prev_* 状态推进：EMA/Wilder/KDJ 递推标量 + BOLL/KDJ
 * 有界窗口 + 前收，任何漏存状态都会在此暴露。递推标量以原值（含 NaN/Inf）
 * 存于 state、仅在产出侧清洗——两条路径共享同一算术，断言精确相等。
 */
class OscillatorVolatilityIndicatorIncrementalTest {

    private static final LocalDate D0 = LocalDate.of(2024, 1, 2);

    @Test
    void incrementalAppendEqualsFullRecomputeOnRandomSeriesAndSplits() {
        Random random = new Random(20260906L);
        for (int iter = 0; iter < 300; iter++) {
            int len = random.nextInt(200);
            List<KlineRow> rows = randomSeries(random, len);

            List<OscillatorVolatilityIndicators> full =
                    OscillatorVolatilityIndicatorCalculator.compute(rows);
            List<OscillatorVolatilityIndicators> incremental = new ArrayList<>(len);

            int split = len == 0 ? 0 : random.nextInt(len + 1);
            OscillatorVolatilityIndicatorCalculator.State state =
                    OscillatorVolatilityIndicatorCalculator.newState();
            for (int i = 0; i < split; i++) {
                OscillatorVolatilityIndicatorCalculator.append(state, rows.get(i));
            }
            for (int i = split; i < len; i++) {
                incremental.add(OscillatorVolatilityIndicatorCalculator.append(state, rows.get(i)));
            }

            assertThat(incremental)
                    .as("iter %d (len=%d, split=%d) 增量尾部与全量不一致", iter, len, split)
                    .containsExactlyElementsOf(full.subList(split, len));
        }
    }

    @Test
    void stateIsPerSymbolColdStartAfterCreation() {
        // 新建状态 = 冷启动：首行 EMA 种子 = 当日 close、RSI = 0、ATR = high−low、窗口列 null
        List<KlineRow> rows = randomSeries(new Random(7L), 1);
        OscillatorVolatilityIndicatorCalculator.State state =
                OscillatorVolatilityIndicatorCalculator.newState();
        OscillatorVolatilityIndicators out =
                OscillatorVolatilityIndicatorCalculator.append(state, rows.get(0));
        assertThat(out.macdDif()).isEqualTo(0.0);
        assertThat(out.rsi6()).isEqualTo(0.0);
        assertThat(out.atr14()).isNotNull();
        assertThat(out.bollUpper()).isNull();
        assertThat(out.kdjK()).isNull();
    }

    private static List<KlineRow> randomSeries(Random random, int len) {
        List<KlineRow> rows = new ArrayList<>(len);
        LocalDate date = D0;
        for (int i = 0; i < len; i++) {
            // 跳过随机周末式缺口，覆盖停牌缺口形态（指标只按行序推进，不看日历）
            date = date.plusDays(1 + random.nextInt(4));
            double close = 1 + random.nextDouble() * 499;
            if (random.nextInt(12) == 0) {
                // 连续一字行（high = low = close，2~13 根）：9 日窗全平时触发
                // KDJ 零区间 skip 分支（upstream cc48d51c2 回移植口径），不变量
                // 必须在该分支上同样逐位成立
                int run = Math.min(2 + random.nextInt(12), len - i);
                Double volume = random.nextInt(20) == 0 ? null : random.nextDouble() * 1e7;
                for (int r = 0; r < run; r++) {
                    rows.add(new KlineRow("600000.SH", date, close, close, close, close,
                            volume, volume == null ? null : close * volume));
                    if (r < run - 1) {
                        date = date.plusDays(1 + random.nextInt(4));
                    }
                }
                i += run - 1;
                continue;
            }
            double spread = close * (0.001 + random.nextDouble() * 0.03);
            Double volume = random.nextInt(20) == 0 ? null : random.nextDouble() * 1e7;
            rows.add(new KlineRow("600000.SH", date, close - spread / 2,
                    close + spread, close - spread, close, volume,
                    volume == null ? null : close * volume));
        }
        return rows;
    }
}
