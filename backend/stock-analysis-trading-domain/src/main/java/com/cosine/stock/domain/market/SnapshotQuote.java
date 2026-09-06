package com.cosine.stock.domain.market;

/**
 * 统一快照行情行（票12）：TickFlow /v1/quotes 与 Fuyao snapshot 归一后的内部形态。
 * symbol 为 thscode 规范形；null 字段 = 上游未披露，禁止补零（ADR-0003 语义）。
 * changePct：上游直供或由 lastPrice/prevClose 推导，缺料即 null。
 */
public record SnapshotQuote(
        String symbol,
        String name,
        Double lastPrice,
        Double prevClose,
        Double open,
        Double high,
        Double low,
        Double volume,
        Double amount,
        Double changePct,
        Long epochMillis) {

    public SnapshotQuote {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("symbol is required");
        }
    }

    /** (last-prev)/prev*100 推导涨跌幅；prev 缺失或为 0 → null（不造数）。 */
    public static Double deriveChangePct(Double last, Double prev) {
        if (last == null || prev == null || prev == 0.0) {
            return null;
        }
        return (last - prev) / prev * 100.0;
    }
}
