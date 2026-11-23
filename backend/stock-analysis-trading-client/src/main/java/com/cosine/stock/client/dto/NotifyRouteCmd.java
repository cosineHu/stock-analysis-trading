package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 事件路由命令（票17）：事件类型 → 渠道集合。quietStart/quietEnd 为 "HH:mm" 字符串
 * （二者同给同缺；start >= end 视为跨午夜窗口）。throttleSec 窗口内事件聚合，0 = 不节流。
 *
 * <p><b>M110 请求键修正</b>：本 record 的组件名原为 camelCase——Jackson 的反序列化
 * 认的是组件名，所以 snake 请求体（移动端 {@code api/notify.ts} 与本文档契约都是
 * snake）落到这里全是 null：{@code eventType=null} → NOTIFY-005「不支持的事件类型:
 * null」，保存路由 100% 失败。现显式映射 snake（反序列化同规则，AGENTS.md 口径）。
 */
public record NotifyRouteCmd(@JsonProperty("event_type") String eventType,
                             @JsonProperty("channel_ids") List<Long> channelIds,
                             @JsonProperty("throttle_sec") Integer throttleSec,
                             @JsonProperty("quiet_start") String quietStart,
                             @JsonProperty("quiet_end") String quietEnd,
                             Boolean enabled) {
}