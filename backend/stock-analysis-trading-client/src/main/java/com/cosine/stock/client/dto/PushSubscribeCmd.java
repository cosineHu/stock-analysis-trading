package com.cosine.stock.client.dto;

/**
 * Web Push 订阅命令（票 M9-06）：浏览器 PushSubscription JSON 的服务端投影——
 * {@code {"endpoint":..., "keys":{"p256dh":...,"auth":...}}}。字段经应用层
 * fail-closed 校验（endpoint https、p256dh 65B 未压缩点、auth 16B，均 base64url）。
 */
public record PushSubscribeCmd(String endpoint, Keys keys) {

    /** RFC 8291 密钥材料（浏览器交付的 base64url，公开密钥性质）。 */
    public record Keys(String p256dh, String auth) {
    }
}
