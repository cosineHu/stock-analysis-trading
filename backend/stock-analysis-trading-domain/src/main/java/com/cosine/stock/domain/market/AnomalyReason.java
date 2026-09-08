package com.cosine.stock.domain.market;

import java.util.List;

/**
 * 当日个股异动原因（票 M3-07，endpoints-special-data.md §3/§4 归一形）：
 * fuyao anomaly-analysis（六类官方词汇 LIMIT_UP/LIMIT_DOWN/SHARP_RISE/
 * SHARP_FALL/RAPID_RALLY/RAPID_DECLINE 的官方解读面）——官方解读文本 +
 * 标签名 + 关键词，供告警解释层注入（INTEGRATION-PLAN §10.10：告警从裸
 * 信号升级为带解释）。
 *
 * <p>null = 上游未披露原样保留（禁止补零/不臆造文案）；keywords 为上游
 * keyword_list 原序快照。一条记录 = 上游一行 item（同一标的可能多行——
 * 多标签各一行，归一层不合并不丢弃）。
 */
public record AnomalyReason(
        String thscode,
        String stockName,
        String tagName,
        String analysisContent,
        List<String> keywords) {
}
