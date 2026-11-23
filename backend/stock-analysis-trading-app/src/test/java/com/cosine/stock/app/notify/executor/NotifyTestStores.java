package com.cosine.stock.app.notify.executor;

import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.cosine.stock.infrastructure.storage.setting.UserSecretEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore;
import com.cosine.stock.infrastructure.storage.setting.UserSecretRepository;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通知域单测内存仓储集合（票17）：渠道 / 用户密钥 / 审计日志。
 */
final class NotifyTestStores {

    private NotifyTestStores() {
    }

    private static void setIdLong(Object entity, String field, long id) {
        try {
            Field f = entity.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(entity, id);   // 字段为包装类型 Long，须用 set（自动装箱）
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 渠道仓储内存实现。 */
    static class Channels extends InMemoryRepo<NotificationChannelEntity, Long>
            implements NotificationChannelRepository {

        Channels() {
            super(NotificationChannelEntity::getId,
                    (e, id) -> setIdLong(e, "id", id), () -> nextLong());
        }

        private static Long nextLong() {
            return SEQ.incrementAndGet();
        }

        private static final AtomicLong SEQ =
                new AtomicLong(0);

        void put(long id, long userId, String type, String name, String config, boolean enabled) {
            NotificationChannelEntity entity = new NotificationChannelEntity(userId, type, name, config, enabled);
            setIdLong(entity, "id", id);
            store.put(id, entity);
        }

        @Override
        public Optional<NotificationChannelEntity> findByUserIdAndId(Long userId, Long id) {
            return Optional.ofNullable(store.get(id)).filter(e -> e.getUserId().equals(userId));
        }

        @Override
        public List<NotificationChannelEntity> findByUserIdOrderByIdAsc(Long userId) {
            return store.values().stream().filter(e -> e.getUserId().equals(userId))
                    .sorted(Comparator.comparing(NotificationChannelEntity::getId)).toList();
        }

        @Override
        public Optional<NotificationChannelEntity> findByUserIdAndName(Long userId, String name) {
            return store.values().stream()
                    .filter(e -> e.getUserId().equals(userId) && e.getName().equals(name)).findFirst();
        }
    }

    /** 用户密钥仓储内存实现（key = userId|provider）。 */
    static class Secrets extends InMemoryRepo<UserSecretEntity, Long> implements UserSecretRepository {

        Secrets() {
            super(UserSecretEntity::getId,
                    (e, id) -> setIdLong(e, "id", id), () -> nextLong());
        }

        private static Long nextLong() {
            return SEQ.incrementAndGet();
        }

        private static final AtomicLong SEQ =
                new AtomicLong(0);

        private static String key(Long userId, String provider) {
            return userId + "|" + provider;
        }

        boolean has(long userId, String provider) {
            return findByUserIdAndProvider(userId, provider).isPresent();
        }

        @Override
        public Optional<UserSecretEntity> findByUserIdAndProvider(Long userId, String provider) {
            return store.values().stream()
                    .filter(e -> e.getUserId().equals(userId) && e.getProvider().equals(provider))
                    .findFirst();
        }
    }

    /**
     * 事件路由存储内存实现（M111 新增 delete / removeChannelFromAllRoutes 后必须有桩）：
     * 继承并替换 JdbcTemplate 路径（与 NotifyDispatchExeTest.FakeRouteStore 同款做法）。
     *
     * <p>这里刻意把「摘空即删整行」也实现出来——单测要能验证删渠道**不会**留下
     * channel_ids = [] 的空壳路由（那行永远发不出去、又会被 NOTIFY-006 拒保存）。
     */
    static class Routes extends NotificationRouteStore {
        final Map<String, NotificationRouteStore.NotifyRoute> routes = new LinkedHashMap<>();

        Routes() {
            super(null);
        }

        private static String key(long userId, String eventType) {
            return userId + ":" + eventType;
        }

        void put(NotificationRouteStore.NotifyRoute route) {
            routes.put(key(route.userId(), route.eventType()), route);
        }

        @Override
        public void upsert(NotificationRouteStore.NotifyRoute route) {
            put(route);
        }

        @Override
        public Optional<NotificationRouteStore.NotifyRoute> find(long userId, String eventType) {
            return Optional.ofNullable(routes.get(key(userId, eventType)));
        }

        @Override
        public List<NotificationRouteStore.NotifyRoute> listByUser(long userId) {
            return routes.values().stream()
                    .filter(r -> r.userId() == userId)
                    .sorted(Comparator.comparing(NotificationRouteStore.NotifyRoute::eventType))
                    .toList();
        }

        @Override
        public List<NotificationRouteStore.NotifyRoute> listEnabledByEventType(String eventType) {
            return routes.values().stream()
                    .filter(r -> r.eventType().equals(eventType) && r.enabled())
                    .toList();
        }

        @Override
        public boolean delete(long userId, String eventType) {
            return routes.remove(key(userId, eventType)) != null;
        }

        @Override
        public int removeChannelFromAllRoutes(long userId, long channelId) {
            List<NotificationRouteStore.NotifyRoute> hit = routes.values().stream()
                    .filter(r -> r.userId() == userId && Arrays.stream(r.channelIds()).anyMatch(id -> id == channelId))
                    .toList();
            for (NotificationRouteStore.NotifyRoute route : hit) {
                long[] kept = Arrays.stream(route.channelIds()).filter(id -> id != channelId).toArray();
                if (kept.length == 0) {
                    routes.remove(key(userId, route.eventType()));   // 摘空 → 整行删除
                } else {
                    put(new NotificationRouteStore.NotifyRoute(route.userId(), route.eventType(), kept,
                            route.throttleSec(), route.quietStart(), route.quietEnd(), route.enabled(),
                            route.updatedAt()));
                }
            }
            return hit.size();
        }

        /** 空壳检测（测试断言用）：为某用户是否残留 channel_ids 为空的路由。 */
        boolean hasEmptyShell(long userId) {
            return routes.values().stream()
                    .anyMatch(r -> r.userId() == userId && r.channelIds().length == 0);
        }
    }

    /** 审计日志仓储内存实现（id 反射补齐，游标查询用）。 */
    static class AuditLogs extends InMemoryRepo<AuditLog, Long> implements AuditLogRepository {

        AuditLogs() {
            super(AuditLog::getId,
                    (e, id) -> setIdLong(e, "id", id), () -> nextLong());
        }

        private static Long nextLong() {
            return SEQ.incrementAndGet();
        }

        private static final AtomicLong SEQ =
                new AtomicLong(0);

        long save(Long userId, String action, String detail) {
            return save(new AuditLog(userId, action, detail)).getId();
        }

        @Override
        public List<AuditLog> findByIdGreaterThanOrderByIdAsc(Long cursor) {
            return store.values().stream()
                    .filter(a -> a.getId() != null && a.getId() > cursor)
                    .sorted(Comparator.comparing(AuditLog::getId)).toList();
        }

        @Override
        public Optional<AuditLog> findTopByOrderByIdDesc() {
            return store.values().stream()
                    .filter(a -> a.getId() != null)
                    .max(Comparator.comparing(AuditLog::getId));
        }

        @Override
        public List<AuditLog> findByUserIdOrderByCreatedAtDesc(Long userId) {
            return List.of();
        }

        @Override
        public List<AuditLog> findByActionAndCreatedAtAfter(String action, Instant since) {
            return List.of();
        }

        @Override
        public List<AuditLog> findByActionAndIdGreaterThanOrderByIdAsc(String action, Long cursor) {
            return store.values().stream()
                    .filter(a -> a.getId() != null && a.getId() > cursor)
                    .filter(a -> action.equals(a.getAction()))
                    .sorted(Comparator.comparing(AuditLog::getId)).toList();
        }
    }
}
