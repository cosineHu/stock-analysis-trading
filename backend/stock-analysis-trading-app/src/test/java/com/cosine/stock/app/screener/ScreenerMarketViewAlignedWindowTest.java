package com.cosine.stock.app.screener;

import java.time.LocalDate;
import java.util.List;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 评估日对齐窗口契约锁（M139 Site 3）：对齐不变量的唯一实现点。
 *
 * <p>语义：前缀截断后要求窗口非空且末根 bar 日期恰为 as_of——停牌（最近一根
 * 落后于 as_of）与数据未到（窗口空）都返回 null，调用方跳过（不告警不补零）。
 * 此前该谓词在 7 处调用点手写，停牌/缺日家族缺陷（M133/M137）正落在这一谓词上。
 */
class ScreenerMarketViewAlignedWindowTest {

    private static final LocalDate D1 = LocalDate.of(2026, 7, 8);
    private static final LocalDate D2 = LocalDate.of(2026, 7, 9);
    private static final LocalDate D3 = LocalDate.of(2026, 7, 10);

    private static StrategyBar bar(LocalDate date, double close) {
        EnrichedRow row = new EnrichedRow("A.SZ", date, close, close, close, close,
                1000.0, 50_000.0, close, close, close, 5.0, 0, 0, null);
        TrendBasicIndicators trend = new TrendBasicIndicators(
                null, null, null, null, null, null, null, null);
        return new StrategyBar(row, trend, null, null);
    }

    @Test
    void alignedWhenLatestBarIsAsOf() {
        List<StrategyBar> bars = List.of(bar(D1, 10.0), bar(D2, 10.5), bar(D3, 11.0));
        StrategyWindow w = ScreenerMarketView.alignedWindow("A.SZ", bars, D3);
        assertThat(w).isNotNull();
        assertThat(w.size()).isEqualTo(3);
        assertThat(w.latest().date()).isEqualTo(D3);
    }

    @Test
    void nullWhenHaltedLatestBarStalesBeforeAsOf() {
        // 停牌形态：末根 D2 早于 asOf=D3 → null（不把 D2 当 D3 评估）
        List<StrategyBar> bars = List.of(bar(D1, 10.0), bar(D2, 10.5));
        assertThat(ScreenerMarketView.alignedWindow("A.SZ", bars, D3)).isNull();
    }

    @Test
    void nullWhenBarsEmpty() {
        assertThat(ScreenerMarketView.alignedWindow("A.SZ", List.of(), D3)).isNull();
    }

    @Test
    void nullWhenAllBarsAfterAsOf() {
        // 数据未到形态：全部 bar 晚于 asOf → 前缀窗空 → null
        List<StrategyBar> bars = List.of(bar(D3, 11.0));
        assertThat(ScreenerMarketView.alignedWindow("A.SZ", bars, D2)).isNull();
    }

    @Test
    void prefixWindowItselfStillTruncatesWithoutAlignment() {
        // prefixWindow 既有契约不变：只截断不做对齐判定（历史面消费方依赖）
        List<StrategyBar> bars = List.of(bar(D1, 10.0), bar(D2, 10.5));
        StrategyWindow w = ScreenerMarketView.prefixWindow("A.SZ", bars, D3);
        assertThat(w.size()).isEqualTo(2);   // 允许 stale 末根
    }
}
