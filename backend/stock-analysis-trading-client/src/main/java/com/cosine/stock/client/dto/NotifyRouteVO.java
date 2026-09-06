package com.cosine.stock.client.dto;

import java.time.Instant;
import java.util.List;

/**
 * 事件路由视图（票17）。
 */
public record NotifyRouteVO(String eventType,
                            List<Long> channelIds,
                            int throttleSec,
                            String quietStart,
                            String quietEnd,
                            boolean enabled,
                            Instant updatedAt) {
}
