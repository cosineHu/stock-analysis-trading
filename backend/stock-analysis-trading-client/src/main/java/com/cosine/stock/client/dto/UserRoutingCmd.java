package com.cosine.stock.client.dto;

/**
 * 用户数据集路由偏好命令（票18）：dataset（枚举名）→ provider（TICKFLOW/FUYAO）。
 * 只影响该用户触发的按需取数；全局能力路由矩阵（票11）不受影响。
 */
public record UserRoutingCmd(String dataset,
                             String provider,
                             Integer priority) {
}
