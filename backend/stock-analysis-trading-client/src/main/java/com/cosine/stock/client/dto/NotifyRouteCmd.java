package com.cosine.stock.client.dto;

import java.util.List;

/**
 * 事件路由命令（票17）：事件类型 → 渠道集合。quietStart/quietEnd 为 "HH:mm" 字符串
 * （二者同给同缺；start >= end 视为跨午夜窗口）。throttleSec 窗口内事件聚合，0 = 不节流。
 */
public record NotifyRouteCmd(String eventType,
                             List<Long> channelIds,
                             Integer throttleSec,
                             String quietStart,
                             String quietEnd,
                             Boolean enabled) {
}
