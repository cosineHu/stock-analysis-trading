package com.cosine.stock.app.notify.executor;

import java.util.List;

/**
 * SYSTEM 路由读者（票17 AC6 端口）：哪些用户配置了某事件类型的启用路由。
 * 生产实现包装 NotificationRouteStore；单测用假实现。
 */
public interface SystemRouteReader {

    /** 配置了该事件类型启用路由的用户 id 列表（SYSTEM 告警扇出目标）。 */
    List<Long> findUserIdsWithEnabledRoute(String eventType);
}
