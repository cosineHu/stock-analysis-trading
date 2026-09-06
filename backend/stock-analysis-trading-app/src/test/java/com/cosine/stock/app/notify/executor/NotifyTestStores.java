package com.cosine.stock.app.notify.executor;

import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.cosine.stock.infrastructure.storage.setting.UserSecretEntity;
import com.cosine.stock.infrastructure.storage.setting.UserSecretRepository;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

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

        private static final java.util.concurrent.atomic.AtomicLong SEQ =
                new java.util.concurrent.atomic.AtomicLong(0);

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

        private static final java.util.concurrent.atomic.AtomicLong SEQ =
                new java.util.concurrent.atomic.AtomicLong(0);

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

    /** 审计日志仓储内存实现（id 反射补齐，游标查询用）。 */
    static class AuditLogs extends InMemoryRepo<AuditLog, Long> implements AuditLogRepository {

        AuditLogs() {
            super(AuditLog::getId,
                    (e, id) -> setIdLong(e, "id", id), () -> nextLong());
        }

        private static Long nextLong() {
            return SEQ.incrementAndGet();
        }

        private static final java.util.concurrent.atomic.AtomicLong SEQ =
                new java.util.concurrent.atomic.AtomicLong(0);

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
