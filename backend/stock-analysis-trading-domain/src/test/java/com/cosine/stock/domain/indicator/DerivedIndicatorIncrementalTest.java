package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 增量 vs 全量一致性不变量（票 M4-04，票02/03 同款）：
 * 随机序列 × 随机切分点下，incremental(prefix) 建态后逐条 append(suffix)
 * 必须与 compute(all) <b>逐位相等</b>（含 null 位置）。
 *
 * <p>状态设计保证两条路径共享同一算术（窗口缓冲直接重算均值/极值/样本 std、
 * EMA 闭式递推标量），因此断言精确相等而非容差相等。覆盖 momentum/EMA/
 * annual_vol/amplitude/prev_close/vol_ma10/high_low_60d 全部 16 列。
 */
class DerivedIndicatorIncrementalTest {

    private static final LocalDate D0 = LocalDate.of(2024, 1, 2);

    @Test
    void incrementalAppendEqualsFullRecomputeOnRandomSeriesAndSplits() {
        Random random = new Random(20260908L);
        for (int iter = 0; iter < 300; iter++) {
            int len = random.nextInt(200);
            List<KlineRow> rows = randomSeries(random, len);

            List<DerivedIndicators> full = DerivedIndicatorCalculator.compute(rows);
            List<DerivedIndicators> incremental = new ArrayList<>(len);

            // 切分点 0（纯增量）.. len（纯全量前缀）双路径推进
            int split = len == 0 ? 0 : random.nextInt(len + 1);
            DerivedIndicatorCalculator.State state = DerivedIndicatorCalculator.newState();
            for (int i = 0; i < split; i++) {
                DerivedIndicatorCalculator.append(state, rows.get(i));
            }
            for (int i = split; i < len; i++) {
                incremental.add(DerivedIndicatorCalculator.append(state, rows.get(i)));
            }

            assertThat(incremental)
                    .as("iter %d (len=%d, split=%d) 增量尾部与全量不一致", iter, len, split)
                    .containsExactlyElementsOf(full.subList(split, len));
        }
    }

    @Test
    void stateIsPerSymbolColdStartAfterCreation() {
        // 新建状态 = 冷启动：首行无 prev_close/窗口，与全量首行一致
        List<KlineRow> rows = randomSeries(new Random(7L), 1);
        DerivedIndicatorCalculator.State state = DerivedIndicatorCalculator.newState();
        DerivedIndicators out = DerivedIndicatorCalculator.append(state, rows.get(0));
        assertThat(out.prevClose()).isNull();
        assertThat(out.amplitude()).isNull();
        assertThat(out.momentum5d()).isNull();
        assertThat(out.volMa10()).isNull();
        assertThat(out.high60d()).isNull();
        assertThat(out.low60d()).isNull();
        assertThat(out.annualVol20d()).isNull();
        // EMA 种子 = 首个 close，行 0 即非 null
        assertThat(out.ema5()).isNotNull();
        assertThat(out.ema60()).isNotNull();
    }

    private static List<KlineRow> randomSeries(Random random, int len) {
        List<KlineRow> rows = new ArrayList<>(len);
        LocalDate date = D0;
        for (int i = 0; i < len; i++) {
            // 跳过随机周末式缺口，覆盖停牌缺口形态（指标只按行序推进，不看日历）
            date = date.plusDays(1 + random.nextInt(4));
            double close = 1 + random.nextDouble() * 499;
            Double volume = random.nextInt(20) == 0 ? null : random.nextDouble() * 1e7;
            rows.add(new KlineRow("600000.SH", date, close * 0.99, close * 1.01,
                    close * 0.98, close, volume,
                    volume == null ? null : close * volume));
        }
        return rows;
    }
}
