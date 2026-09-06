package com.cosine.stock.app.notify.gateway;

import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;

import java.util.Map;
import java.util.Set;

/**
 * 推送网关端口（票17）：渠道投递的最小依赖面。实现方拿到的是
 * 敏感子集已解密合并后的 {@link Delivery}——网关自身不接触密钥存储。
 * 邮件通道为可替换网关（AC3：假 SMTP 或可替换 Gateway，MVP 为日志网关，
 * 交换点见 {@link EmailNotifyGateway}；单测以记录型假实现验证接缝）。
 */
public interface NotifyGateway {

    /** 本网关承接的渠道类型（一个实现可承接多种 webhook 变体）。 */
    Set<ChannelType> supports();

    /** 投递一次；失败以 ok=false 表达，绝不向调用方抛 500。 */
    SendResult send(Delivery delivery);

    /**
     * 一次投递：config 为已合并 secret（解密瞬间）后的完整非敏感视图；
     * secret 单列供签名/头密钥等场景，禁止落日志。
     */
    record Delivery(long channelId, ChannelType channelType, Map<String, String> config,
                    String secret, EventType eventType, String title, String message) {
    }

    /** 投递结果（latencyMs 供观测；error 已脱敏截断）。 */
    record SendResult(boolean ok, String error, long latencyMs) {
    }
}
