package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 增量 vs 全量一致性不变量（票 M2-02，spec Testing Decisions「内部不变量」）：
 * 随机序列 × 随机切分点下，incremental(prefix) 建态后逐条 append(suffix)
 * 必须与 compute(all) <b>逐位相等</b>（含 null 位置）。
 *
 * <p>该不变量是比 Python 对拍更快回归的内部守护：任何 prev_* 状态推进缺陷
 * （漏存前值/窗口状态/除权参考价）都会在此暴露，而无需 golden fixture。
 * 状态设计保证两条路径共享同一算术（窗口缓冲直接重算均值），
 * 因此断言精确相等而非容差相等。
 */
class TrendBasicIndicatorIncrementalTest {

    private static final LocalDate D0 = LocalDate.of(2024, 1, 2);

    @Test
    void incrementalAppendEqualsFullRecomputeOnRandomSeriesAndSplits() {
        Random random = new Random(20260906L);
        for (int iter = 0; iter < 300; iter++) {
            int len = random.nextInt(200);
            List<KlineRow> rows = randomSeries(random, len);

            List<TrendBasicIndicators> full = TrendBasicIndicatorCalculator.compute(rows);
            List<TrendBasicIndicators> incremental = new ArrayList<>(len);

            // 切分点 0（纯增量）.. len（纯全量前缀）双路径推进
            int split = len == 0 ? 0 : random.nextInt(len + 1);
            TrendBasicIndicatorState state = TrendBasicIndicatorCalculator.newState();
            for (int i = 0; i < split; i++) {
                TrendBasicIndicatorCalculator.append(state, rows.get(i));
            }
            for (int i = split; i < len; i++) {
                incremental.add(TrendBasicIndicatorCalculator.append(state, rows.get(i)));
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
        TrendBasicIndicatorState state = TrendBasicIndicatorCalculator.newState();
        TrendBasicIndicators out = TrendBasicIndicatorCalculator.append(state, rows.get(0));
        assertThat(out.changePct()).isNull();
        assertThat(out.ma5()).isNull();
        assertThat(out.volMa5()).isNull();
        assertThat(out.volRatio5d()).isNull();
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
