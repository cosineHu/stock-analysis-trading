package com.cosine.stock.app.notify.executor;

import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore;
import org.springframework.stereotype.Component;

import java.util.List;

/** {@link SystemRouteReader} 生产实现：包装 NotificationRouteStore。 */
@Component
class StoreBackedSystemRouteReader implements SystemRouteReader {

    private final NotificationRouteStore routeStore;

    StoreBackedSystemRouteReader(NotificationRouteStore routeStore) {
        this.routeStore = routeStore;
    }

    @Override
    public List<Long> findUserIdsWithEnabledRoute(String eventType) {
        return routeStore.listEnabledByEventType(eventType).stream()
                .map(NotificationRouteStore.NotifyRoute::userId)
                .distinct()
                .toList();
    }
}
