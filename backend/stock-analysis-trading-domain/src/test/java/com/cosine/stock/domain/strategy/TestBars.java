package com.cosine.stock.domain.strategy;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 策略单元测试脚手架（domain test）：链式构造合成 bar/窗口，
 * 指标值显式注入（真假分支完全受控）。缺省：OHLC=10/10.5/9.5/10、
 * volume=1000、amount=1e6、raw=close、连板计数 0、指标列 null。
 */
public final class TestBars {

    private TestBars() {
    }

    /** 单 bar 链式 builder。 */
    public static final class Bar {
        private final String symbol;
        private final LocalDate date;
        private double open = 10.0;
        private double high = 10.5;
        private double low = 9.5;
        private double close = 10.0;
        private Double volume = 1000.0;
        private Double amount = 1_000_000.0;
        private Double turnoverRate = null;
        private long consecutiveLimitUps = 0;
        private long consecutiveLimitDowns = 0;
        private Double ma5;
        private Double ma10;
        private Double ma20;
        private Double ma30;
        private Double ma60;
        private Double volMa5;
        private Double volRatio5d;
        private Double changePct;
        private Double macdDif;
        private Double macdDea;
        private Double rsi6;
        private Double rsi14;
        private Double rsi24;
        private Double bollUpper;
        private Double bollLower;
        private Double kdjK;
        private Double kdjD;
        private Double kdjJ;
        private Double atr14;

        private Bar(String symbol, LocalDate date) {
            this.symbol = symbol;
            this.date = date;
        }

        public Bar ohlc(double open, double high, double low, double close) {
            this.open = open;
            this.high = high;
            this.low = low;
            this.close = close;
            return this;
        }

        public Bar close(double close) {
            this.close = close;
            this.high = Math.max(high, close);
            this.low = Math.min(low, close);
            return this;
        }

        public Bar volume(Double volume) {
            this.volume = volume;
            return this;
        }

        public Bar amount(Double amount) {
            this.amount = amount;
            return this;
        }

        public Bar turnoverRate(Double turnoverRate) {
            this.turnoverRate = turnoverRate;
            return this;
        }

        public Bar consec(long ups, long downs) {
            this.consecutiveLimitUps = ups;
            this.consecutiveLimitDowns = downs;
            return this;
        }

        public Bar trend(Double ma5, Double ma10, Double ma20, Double ma60,
                         Double volRatio5d, Double changePct) {
            this.ma5 = ma5;
            this.ma10 = ma10;
            this.ma20 = ma20;
            this.ma60 = ma60;
            this.volRatio5d = volRatio5d;
            this.changePct = changePct;
            return this;
        }

        public Bar ma5(Double v) {
            this.ma5 = v;
            return this;
        }

        public Bar ma10(Double v) {
            this.ma10 = v;
            return this;
        }

        public Bar ma20(Double v) {
            this.ma20 = v;
            return this;
        }

        public Bar ma60(Double v) {
            this.ma60 = v;
            return this;
        }

        public Bar volRatio5d(Double v) {
            this.volRatio5d = v;
            return this;
        }

        public Bar changePct(Double v) {
            this.changePct = v;
            return this;
        }

        public Bar macd(Double dif, Double dea) {
            this.macdDif = dif;
            this.macdDea = dea;
            return this;
        }

        public Bar rsi14(Double v) {
            this.rsi14 = v;
            return this;
        }

        public Bar boll(Double upper, Double lower) {
            this.bollUpper = upper;
            this.bollLower = lower;
            return this;
        }

        public Bar rsi6(Double v) {
            this.rsi6 = v;
            return this;
        }

        public Bar rsi24(Double v) {
            this.rsi24 = v;
            return this;
        }

        public Bar kdj(Double k, Double d, Double j) {
            this.kdjK = k;
            this.kdjD = d;
            this.kdjJ = j;
            return this;
        }

        public Bar atr14(Double v) {
            this.atr14 = v;
            return this;
        }

        public StrategyBar build() {
            EnrichedRow enriched = new EnrichedRow(symbol, date, open, high, low, close,
                    volume, amount, close, high, low, turnoverRate,
                    consecutiveLimitUps, consecutiveLimitDowns, null);
            TrendBasicIndicators trend = new TrendBasicIndicators(
                    ma5, ma10, ma20, ma30, ma60, volMa5, volRatio5d, changePct);
            OscillatorVolatilityIndicators osc = new OscillatorVolatilityIndicators(
                    macdDif, macdDea, null, rsi6, rsi14, rsi24, bollUpper, bollLower,
                    kdjK, kdjD, kdjJ, atr14);
            return new StrategyBar(enriched, trend, osc, null);
        }
    }

    public static Bar bar(String symbol, LocalDate date) {
        return new Bar(symbol, date);
    }

    public static StrategyWindow window(String symbol, List<StrategyBar> bars) {
        return new StrategyWindow(symbol, null, bars);
    }

    /** 便捷：n 根「平价」bar（OHLC 相同、无指标），用于自定义窗口的打底。 */
    public static List<StrategyBar> flatBars(String symbol, LocalDate start, int n, double close) {
        List<StrategyBar> bars = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            bars.add(bar(symbol, start.plusDays(i)).close(close).build());
        }
        return bars;
    }

    /** 便捷：按给定收盘序列打底（跳空/涨跌形态测试用）。 */
    public static List<StrategyBar> closes(String symbol, LocalDate start, double... closes) {
        List<StrategyBar> bars = new ArrayList<>();
        for (int i = 0; i < closes.length; i++) {
            bars.add(bar(symbol, start.plusDays(i)).close(closes[i]).build());
        }
        return bars;
    }

    /** 策略缺省参数。 */
    public static StrategyParams defaults(BuiltinStrategy strategy) {
        return StrategyParams.defaults(strategy.paramsSchema());
    }

    /** 窗口截至最后一根 bar 的前缀视图（逐日滑窗评估用）。 */
    public static StrategyWindow prefix(String symbol, String name, List<StrategyBar> bars, int endInclusive) {
        return new StrategyWindow(symbol, name, bars.subList(0, endInclusive + 1));
    }
}
