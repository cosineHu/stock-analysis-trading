package com.cosine.stock.domain.market;

/**
 * fuyao 涨停股票池单行（endpoints-special-data.md §1，票 M3-02）。
 * 官方口径：seal_money=封单金额（元）、continue_day_cnt=连板天数、
 * limit_up_reason/is_st/is_new 为池侧标注。null = 未披露原样保留（禁止补零）。
 */
public record LimitUpPoolEntry(
        String thscode,
        String name,
        Boolean isSt,
        Boolean isNew,
        Double lastPrice,
        Double changePct,
        String limitUpTime,
        String limitUpReason,
        String continueDayText,
        Integer continueDayCnt,
        Double sealMoney,
        Double maxSealMoney) {
}
