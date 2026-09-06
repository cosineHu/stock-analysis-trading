package com.cosine.stock.client.dto;

import java.time.Instant;

/**
 * 用户数据集路由偏好视图（票18）。
 */
public record UserRoutingVO(String dataset,
                            String provider,
                            int priority,
                            Instant updatedAt) {
}
