package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyRegistry;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 后复权回测的整手/记账口径（M150）：面板价 = 交易所价 × scale 时，「一手 = 100 股」
 * 必须回到交易所口径成立——份额留在缩放空间（{@code lots×100/scale}），成交金额
 * 是交易所金额（分位取整），逐笔成交价回交易所口径展示。
 *
 * <p>锁法：同一份 fixture 跑两遍（只在价格刻度上不同），断言两口径的<b>手数、
 * 交易所现金、交易所成交价完全相同</b>，而份额相差 scale 倍。若按缩放后价格直接
 * 取整，一手成本被放大 scale 倍，手数会掉到 1/scale——本锁立刻红。
 */
class HfqBacktestScaleTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);
    private static final LocalDate D2 = LocalDate.of(2025, 6, 3);
    private static final LocalDate D3 = LocalDate.of(2025, 6, 4);
    private static final LocalDate D4 = LocalDate.of(2025, 6, 5);
    private static final double SCALE = 2.0;

    private static StrategyBar bar(LocalDate date, double open, double high, double low,
                                   double close, double ma5, double ma20, double ma60,
                                   double volRatio5d, double scale) {
        EnrichedRow row = new EnrichedRow("A.SZ", date,
                open * scale, high * scale, low * scale, close * scale,
                1_000_000.0, null, close, high, low, null, 0, 0, null);
        TrendBasicIndicators trend = new TrendBasicIndicators(
                ma5 * scale, null, ma20 * scale, null, ma60 * scale, null, volRatio5d, null);
        return new StrategyBar(row, trend, null, null);
    }

    /** 同一交易日序列；scale=1 → qfq 面板，scale=2 → hfq 面板（价格已放大）。 */
    private static StrategyBacktestService.PanelData panel(double scale) {
        Map<String, List<StrategyBar>> bars = new TreeMap<>();
        bars.put("A.SZ", List.of(
                bar(D1, 10.0, 10.2, 9.9, 10.0, 9.5, 10.0, 9.0, 1.0, scale),
                bar(D2, 10.0, 10.7, 10.3, 10.5, 9.8, 10.0, 9.0, 1.0, scale),
                bar(D3, 10.5, 11.2, 10.8, 11.0, 11.5, 10.0, 9.0, 2.0, scale),
                bar(D4, 11.0, 11.7, 11.3, 11.55, 11.6, 10.2, 9.0, 1.0, scale)));
        if (scale == 1.0) {
            return new StrategyBacktestService.PanelData(bars, Map.of("A.SZ", "模拟A"));
        }
        Map<LocalDate, Double> scales = new TreeMap<>();
        for (LocalDate date : List.of(D1, D2, D3, D4)) {
            scales.put(date, scale);
        }
        return new StrategyBacktestService.PanelData(bars, Map.of("A.SZ", "模拟A"),
                PriceBasis.HFQ, Map.of("A.SZ", scales));
    }

    private static TradeRecord run(StrategyBacktestService.PanelData data) {
        var request = StrategyBacktestService.StrategyBacktestRequest.builder()
                .data(data)
                .registry(StrategyRegistry.withBuiltinDefaults())
                .entryStrategies("ma_golden_cross")
                .exitStrategies("ma_golden_cross")
                .path(StrategyBacktestService.Path.PORTFOLIO)
                .build();
        SimResult result = StrategyBacktestService.run(request);
        assertThat(result.stats().error()).isNull();
        assertThat(result.trades()).hasSize(1);
        return result.trades().getFirst();
    }

    @Test
    void hfqMatchesQfqInExchangeSpaceAndScalesShares() {
        TradeRecord qfq = run(panel(1.0));
        TradeRecord hfq = run(panel(SCALE));

        // 份额在缩放空间：hfq 份额 × scale = qfq 份额（同样的交易所股数）
        assertThat(hfq.shares() * SCALE).isCloseTo(qfq.shares(), within(1e-6));
        // 手数、交易所现金、交易所成交价三面对齐
        assertThat(hfq.lots()).isCloseTo(qfq.lots(), within(1e-9));
        assertThat(hfq.entryValue()).isCloseTo(qfq.entryValue(), within(0.02));
        assertThat(hfq.exitValue()).isCloseTo(qfq.exitValue(), within(0.02));
        assertThat(hfq.entryPrice()).isCloseTo(qfq.entryPrice(), within(1e-6));
        assertThat(hfq.exitPrice()).isCloseTo(qfq.exitPrice(), within(1e-6));
        // 整手约束在交易所口径成立（缩放空间的份额乘以 scale 才是整百股）
        assertThat(hfq.shares() * SCALE % 100).isCloseTo(0.0, within(1e-6));
    }
}
