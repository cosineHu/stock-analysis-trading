package com.cosine.stock.domain.market;

import java.time.LocalDate;

/**
 * 内部统一日K行（票10 tracer bullet）。
 * symbol 为 thscode 规范形（600519.SH）；volume/amount 可空——
 * 上游未披露就是 null，禁止补零（ADR：null=未披露语义）。
 */
public record KlineRow(
        String symbol,
        LocalDate date,
        double open,
        double high,
        double low,
        double close,
        Double volume,
        Double amount) {

    public KlineRow {
        if (symbol == null || date == null) {
            throw new IllegalArgumentException("symbol and date are required");
        }
    }
}
