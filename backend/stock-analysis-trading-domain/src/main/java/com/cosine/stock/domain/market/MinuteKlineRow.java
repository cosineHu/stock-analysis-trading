package com.cosine.stock.domain.market;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 分钟K行（票12）：datetime 为北京墙钟（TickFlow 毫秒时间戳折算）。
 * open 可空（api-contract MinuteKlineRow：部分数据源无真实分钟 open）；
 * volume/amount 缺料即 null，禁止补零。
 */
public record MinuteKlineRow(
        String symbol,
        LocalDateTime datetime,
        Double open,
        double high,
        double low,
        double close,
        Double volume,
        Double amount) {

    public MinuteKlineRow {
        if (symbol == null || datetime == null) {
            throw new IllegalArgumentException("symbol and datetime are required");
        }
    }

    /** datetime 对应的 UTC 毫秒（Parquet 落盘键，与北京墙钟折算互逆）。 */
    public long tsMs() {
        return datetime.atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
    }
}
