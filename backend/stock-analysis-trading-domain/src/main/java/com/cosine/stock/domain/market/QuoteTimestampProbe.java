package com.cosine.stock.domain.market;

import java.time.Instant;
import java.util.Optional;

/**
 * 行情时间戳探针（TSP：拉一篮流动性票快照取 max(timestamp)）。
 * {@link Optional#empty()} 表示无实时权限 / 网络失败 / 无有效戳。
 */
public interface QuoteTimestampProbe {

    Optional<Instant> latestQuoteTimestamp();
}
