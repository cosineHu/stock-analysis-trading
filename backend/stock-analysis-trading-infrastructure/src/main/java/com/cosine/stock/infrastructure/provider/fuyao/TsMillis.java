package com.cosine.stock.infrastructure.provider.fuyao;

/**
 * 毫秒 Unix 时间戳参数（fuyao 契约时间形态之一）。
 * 与日期字符串形态（如复权事件流的 YYYY-MM-DD）在类型层互斥，
 * 无法把 ms 值拼进日期参数（ADR-0003 契约陷阱：两形态不混用）。
 */
public record TsMillis(long value) {

    public TsMillis {
        if (value <= 0) {
            throw new IllegalArgumentException("ts_millis must be positive: " + value);
        }
    }
}
