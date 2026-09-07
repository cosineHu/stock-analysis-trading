package com.cosine.stock.app.realtime;

import java.util.List;
import java.util.Map;

/**
 * 告警推送端口（票 M3-04）：应用层发布告警时向<b>该用户本人</b>的已订阅通道推送，
 * 实现位于 adapter（SSE emitter 注册表复用，与 {@link QuotePushPort} 同一注册表）。
 * 端口方向保持 app 不依赖 web 层。
 *
 * <p><b>按用户定向</b>（审查收口，多用户隔离红线）：告警内容含用户自定义文本
 * （rule_name/symbol/message），只允许推给归属用户的连接——TSP 的「全局扇出」
 * 是单人自托管语义，本仓多用户体系（INTEGRATION-PLAN §九）不得沿用。
 */
public interface AlertPushPort {

    /**
     * 向 {@code username} 的连接推送一轮 {@code strategy_alert} 事件（api-contract
     * §2.1：data = {@code {alerts: StrategyAlertEvent[]}}，元素形状 = AlertEvent
     * 契约键全集、缺源 null 保留）。该用户无活跃连接 → no-op。
     */
    void pushStrategyAlerts(String username, List<Map<String, Object>> alerts);
}
