package com.cosine.stock.client.dto;

/**
 * 生效数据集路由视图（票18）：source=USER 表示用户偏好覆盖，GLOBAL 表示票11
 * 全局能力路由矩阵兜底（未设置偏好时）。全局管道只消费 GLOBAL 侧。
 */
public record EffectiveRouteVO(String dataset,
                               String provider,
                               String source) {
}
