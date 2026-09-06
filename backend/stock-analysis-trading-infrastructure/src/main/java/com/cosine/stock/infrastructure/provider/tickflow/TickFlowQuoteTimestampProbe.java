package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.QuoteTimestampProbe;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 行情时间戳探针实现（票15，移植自 TSP trading_day.py 戳探针）：
 * 拉一小篮流动性票快照（/v1/quotes）取 max(timestamp)，
 * 戳日期 == 今天 ⇔ 交易日。
 *
 * <p>API Key 走环境变量 TICKFLOW_API_KEY（none 档无 quote.batch 能力时
 * 客户端 fail-closed 抛错 → 本类吞掉返回 empty，探针降级到 UNKNOWN）。
 */
public class TickFlowQuoteTimestampProbe implements QuoteTimestampProbe {

    /** TSP _BASKET 口径：一小篮高流动性标的，只为取最新时间戳。 */
    static final List<String> BASKET = List.of("600519.SH", "000001.SZ");

    private final TickFlowClient client;

    public TickFlowQuoteTimestampProbe(TickFlowClient client) {
        this.client = client;
    }

    @Override
    public Optional<Instant> latestQuoteTimestamp() {
        try {
            JsonNode data = client.quotesBatch(System.getenv("TICKFLOW_API_KEY"), BASKET);
            long max = Long.MIN_VALUE;
            boolean any = false;
            if (data.isArray()) {
                for (JsonNode q : data) {
                    JsonNode ts = q.get("timestamp");
                    if (ts != null && ts.canConvertToLong()) {
                        max = Math.max(max, ts.asLong());
                        any = true;
                    }
                }
            }
            return any ? Optional.of(Instant.ofEpochMilli(max)) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }
}
