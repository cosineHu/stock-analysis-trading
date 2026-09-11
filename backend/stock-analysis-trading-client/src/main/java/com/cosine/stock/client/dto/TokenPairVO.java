package com.cosine.stock.client.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * App 端 token 对（M10a 票01，§11.5）：login/refresh 成功响应（裸对象，无 COLA
 * 信封——移动端直读字段）。refresh 原文仅在本响应出现一次（落库只存 SHA-256 hash，
 * §9.4 不入日志不留证）。snake 契约键经 {@code @JsonProperty} 显式映射
 * （AGENTS.md：Jackson3 按 accessor 名序列化，不加注解输出 camelCase）。
 */
public record TokenPairVO(
        @JsonProperty("access_token") String accessToken,
        @JsonProperty("refresh_token") String refreshToken,
        @JsonProperty("token_type") String tokenType,
        @JsonProperty("expires_in") int expiresIn,
        @JsonProperty("device_id") String deviceId) {

    public static final String TOKEN_TYPE_BEARER = "Bearer";
}
