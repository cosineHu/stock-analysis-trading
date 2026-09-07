package com.cosine.stock.domain.market;

/**
 * 单标的估值快照（票 M2-08，fuyao /api/a-share/valuations/snapshot 行）：
 * 五个最新口径估值指标，null = 未披露（原样保留，禁止补零）。
 *
 * @param symbol thscode canonical 形态
 */
public record ValuationSnapshot(String symbol,
                                Double peTtm,
                                Double peMrq,
                                Double pbMrq,
                                Double psTtm,
                                Double pcfTtm) {
}
