package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * App 版本协商视图（GET /api/app/min-version，M10a 票02，§11.5-3）：免认证。
 * 缺省 "0.0.0"（app.app-version.min/latest 未配置即不强制）。snake 契约键经
 * {@code @JsonProperty} 显式映射。
 */
public record MinVersionVO(
        @JsonProperty("min_version") String minVersion,
        @JsonProperty("latest_version") String latestVersion) {
}
