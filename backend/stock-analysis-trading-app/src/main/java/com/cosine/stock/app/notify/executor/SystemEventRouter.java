package com.cosine.stock.app.notify.executor;

/**
 * 事件路由投递端口（票17）：SYSTEM 桥对分发器的最小依赖面
 * （{@link NotifyDispatchExe} 实现 —— UserSecretCmdExe/UserSecretProvider 同款接缝）。
 */
public interface SystemEventRouter {

    /** 按该用户的路由投递一条事件（throttle/免打扰/多渠道语义见 NotifyDispatchExe）。 */
    void route(long userId, String title, String message);
}
