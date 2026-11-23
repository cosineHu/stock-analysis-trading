package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;

/**
 * 事件路由视图（票17）。
 *
 * <p><b>M110 契约键修正</b>：原样输出 camelCase（eventType/channelIds/throttleSec/
 * quietStart/quietEnd/updatedAt），与移动端 {@code api/notify.ts} 的 snake 读法
 * 全面错位——{@code existing.event_type === 'MONITOR_HIT'} 恒不命中，界面永远
 * 「未配置路由」，SAVE 走 {@link NotifyRouteCmd} 同样 camel 入参，snake 体落成
 * null 字段 → NOTIFY-005「不支持的事件类型: null」（移动端保存路由 100% 失败，
 * 且错误文案把人指向「事件类型」而不是「键名」）。现按契约显式映射为 snake。
 */
public record NotifyRouteVO(@JsonProperty("event_type") String eventType,
                            @JsonProperty("channel_ids") List<Long> channelIds,
                            @JsonProperty("throttle_sec") int throttleSec,
                            @JsonProperty("quiet_start") String quietStart,
                            @JsonProperty("quiet_end") String quietEnd,
                            boolean enabled,
                            @JsonProperty("updated_at") Instant updatedAt) {
}