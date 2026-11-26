package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;

import java.time.LocalDate;

/**
 * enriched 落盘 15 列 writer 侧模型（票 M2-02；列集/列序 =
 * TSP pipeline.ENRICHED_STORAGE_COLS）：
 * symbol/date + 前复权 OHLC + volume/amount 直通 + raw_close/raw_high/raw_low
 * （未复权保留）+ turnover_rate + consecutive_limit_ups/downs + quote_ts。
 *
 * <p>组合边界：指标族在<b>前复权价</b>上计算（{@code raw} 提供未复权原值、
 * {@code adjusted} 提供复权价）；连板/连跌由 {@link LimitStreakCalculator}
 * （联动 {@link com.cosine.stock.domain.market.PriceLimits}，含主板 ST 历史口径）
 * 产出；turnover_rate（需当时流通股本，不可回推）与 quote_ts（盘后校验时间戳）
 * 本票不接线，显式 null。
 */
public record EnrichedRow(
        String symbol,
        LocalDate date,
        double open,
        double high,
        double low,
        double close,
        Double volume,
        Double amount,
        double rawClose,
        double rawHigh,
        double rawLow,
        Double turnoverRate,
        long consecutiveLimitUps,
        long consecutiveLimitDowns,
        Long quoteTs) {

    public EnrichedRow {
        if (symbol == null || date == null) {
            throw new IllegalArgumentException("symbol and date are required");
        }
    }

    /** 由 raw + 前复权行 + 连板计数组装（未接线列保持 null）。 */
    public static EnrichedRow of(KlineRow raw, KlineRow adjusted, LimitStreak streaks) {
        return builder(raw, adjusted).streaks(streaks).build();
    }

    /**
     * 前复权行情视图（票 M2-04 读取侧）：open/high/low/close 已是前复权价，
     * volume/amount 直通——kline 端点 enriched 优先路径以本视图直接供
     * 指标计算（无需再复权）。raw_* 列不在视图内（端点契约无此列）。
     */
    public KlineRow adjusted() {
        return new KlineRow(symbol, date, open, high, low, close, volume, amount);
    }

    /**
     * 价四列替换副本（M150 后复权投影）：只换 qfq 四价，raw 三价/量额/连板/
     * 换手/quote_ts 原样——raw 是交易所口径的既有消费面，不得跟着缩放。
     */
    public EnrichedRow withPrices(double newOpen, double newHigh, double newLow, double newClose) {
        return new EnrichedRow(symbol, date, newOpen, newHigh, newLow, newClose, volume, amount,
                rawClose, rawHigh, rawLow, turnoverRate, consecutiveLimitUps,
                consecutiveLimitDowns, quoteTs);
    }

    /** 组装 builder：raw 与 adjusted 须同 symbol/date；缺省 streaks=(0,0)。 */
    public static Builder builder(KlineRow raw, KlineRow adjusted) {
        if (!raw.symbol().equals(adjusted.symbol()) || !raw.date().equals(adjusted.date())) {
            throw new IllegalArgumentException(
                    "raw/adjusted symbol-date mismatch: " + raw.symbol() + " " + raw.date()
                            + " vs " + adjusted.symbol() + " " + adjusted.date());
        }
        Builder b = new Builder();
        b.symbol = raw.symbol();
        b.date = raw.date();
        b.open = adjusted.open();
        b.high = adjusted.high();
        b.low = adjusted.low();
        b.close = adjusted.close();
        b.volume = raw.volume();
        b.amount = raw.amount();
        b.rawClose = raw.close();
        b.rawHigh = raw.high();
        b.rawLow = raw.low();
        return b;
    }

    /** 未接线列（turnover_rate/quote_ts）随后续票经 builder 显式补齐。 */
    public static final class Builder {
        private String symbol;
        private LocalDate date;
        private double open;
        private double high;
        private double low;
        private double close;
        private Double volume;
        private Double amount;
        private double rawClose;
        private double rawHigh;
        private double rawLow;
        private Double turnoverRate;
        private long consecutiveLimitUps;
        private long consecutiveLimitDowns;
        private Long quoteTs;

        private Builder() {
        }

        public Builder streaks(LimitStreak streaks) {
            this.consecutiveLimitUps = streaks.ups();
            this.consecutiveLimitDowns = streaks.downs();
            return this;
        }

        public Builder turnoverRate(Double turnoverRate) {
            this.turnoverRate = turnoverRate;
            return this;
        }

        public Builder quoteTs(Long quoteTs) {
            this.quoteTs = quoteTs;
            return this;
        }

        public EnrichedRow build() {
            return new EnrichedRow(symbol, date, open, high, low, close, volume, amount,
                    rawClose, rawHigh, rawLow, turnoverRate,
                    consecutiveLimitUps, consecutiveLimitDowns, quoteTs);
        }
    }
}
