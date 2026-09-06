package com.cosine.stock.domain.market.adjustment;

/**
 * 复权事件/因子来源（票14，双主源 ADR-0003）。
 * BOTH = 同一 (symbol, exDate) 两源都有事件——fuyao 口径为主基准，
 * TickFlow 仅作校验（含配股的交易所公式只存在于 fuyao 口径）。
 */
public enum AdjustmentSource {
    FUYAO, TICKFLOW, BOTH
}
