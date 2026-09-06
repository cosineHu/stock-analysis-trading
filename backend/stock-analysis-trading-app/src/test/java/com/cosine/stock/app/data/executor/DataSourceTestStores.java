package com.cosine.stock.app.data.executor;

import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.datasource.UserDataSourceEntity;
import com.cosine.stock.infrastructure.storage.datasource.UserDataSourceRepository;
import com.cosine.stock.infrastructure.storage.setting.UserSecretEntity;
import com.cosine.stock.infrastructure.storage.setting.UserSecretRepository;
import org.springframework.data.repository.CrudRepository;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 数据源域单测内存仓储集合（票18 S2）：数据源 / 用户密钥 / 审计日志。
 * 与票17 NotifyTestStores 同款 —— Spring Data 4 CrudRepository 全抽象方法内存实现。
 */
final class DataSourceTestStores {

    private DataSourceTestStores() {
    }

    private static void setIdLong(Object entity, long id) {
        try {
            Field f = entity.getClass().getDeclaredField("id");
            f.setAccessible(true);
            f.set(entity, id);   // 字段为包装类型 Long，须用 set（自动装箱）
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    abstract static class InMemoryRepo<T, ID> implements CrudRepository<T, ID> {

        final Map<ID, T> store = new LinkedHashMap<>();
        private final Function<T, ID> idOf;
        private final BiConsumer<T, ID> idSetter;
        private final Supplier<ID> idGen;

        InMemoryRepo(Function<T, ID> idOf, BiConsumer<T, ID> idSetter, Supplier<ID> idGen) {
            this.idOf = idOf;
            this.idSetter = idSetter;
            this.idGen = idGen;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <S extends T> S save(S entity) {
            ID id = idOf.apply(entity);
            if (id == null) {
                ID generated = idGen.get();
                idSetter.accept(entity, generated);
                id = generated;
            }
            store.put(id, entity);
            return entity;
        }

        @Override
        public <S extends T> List<S> saveAll(Iterable<S> entities) {
            List<S> out = new ArrayList<>();
            entities.forEach(e -> out.add(save(e)));
            return out;
        }

        @Override
        public Optional<T> findById(ID id) {
            return Optional.ofNullable(store.get(id));
        }

        @Override
        public boolean existsById(ID id) {
            return store.containsKey(id);
        }

        @Override
        public List<T> findAll() {
            return List.copyOf(store.values());
        }

        @Override
        public List<T> findAllById(Iterable<ID> ids) {
            List<T> out = new ArrayList<>();
            for (Iterator<ID> it = ids.iterator(); it.hasNext(); ) {
                Optional.ofNullable(store.get(it.next())).ifPresent(out::add);
            }
            return out;
        }

        @Override
        public long count() {
            return store.size();
        }

        @Override
        public void deleteById(ID id) {
            store.remove(id);
        }

        @Override
        public void delete(T entity) {
            store.remove(idOf.apply(entity));
        }

        @Override
        public void deleteAllById(Iterable<? extends ID> ids) {
            for (Iterator<? extends ID> it = ids.iterator(); it.hasNext(); ) {
                store.remove(it.next());
            }
        }

        @Override
        public void deleteAll(Iterable<? extends T> entities) {
            entities.forEach(this::delete);
        }

        @Override
        public void deleteAll() {
            store.clear();
        }
    }

    /** 数据源仓储内存实现。 */
    static class DataSources extends InMemoryRepo<UserDataSourceEntity, Long>
            implements UserDataSourceRepository {

        private static final AtomicLong SEQ = new AtomicLong(0);

        DataSources() {
            super(UserDataSourceEntity::getId,
                    (e, id) -> setIdLong(e, id), SEQ::incrementAndGet);
        }

        @Override
        public List<UserDataSourceEntity> findByUserIdOrderByIdAsc(Long userId) {
            return store.values().stream().filter(e -> e.getUserId().equals(userId))
                    .sorted(Comparator.comparing(UserDataSourceEntity::getId)).toList();
        }

        @Override
        public Optional<UserDataSourceEntity> findByUserIdAndId(Long userId, Long id) {
            return Optional.ofNullable(store.get(id)).filter(e -> e.getUserId().equals(userId));
        }

        @Override
        public Optional<UserDataSourceEntity> findByUserIdAndName(Long userId, String name) {
            return store.values().stream()
                    .filter(e -> e.getUserId().equals(userId) && e.getName().equals(name))
                    .findFirst();
        }
    }

    /** 用户密钥仓储内存实现。 */
    static class Secrets extends InMemoryRepo<UserSecretEntity, Long>
            implements UserSecretRepository {

        private static final AtomicLong SEQ = new AtomicLong(0);

        Secrets() {
            super(UserSecretEntity::getId,
                    (e, id) -> setIdLong(e, id), SEQ::incrementAndGet);
        }

        @Override
        public Optional<UserSecretEntity> findByUserIdAndProvider(Long userId, String provider) {
            return store.values().stream()
                    .filter(e -> e.getUserId().equals(userId) && e.getProvider().equals(provider))
                    .findFirst();
        }
    }

    /** 审计日志仓储内存实现。 */
    static class AuditLogs extends InMemoryRepo<AuditLog, Long> implements AuditLogRepository {

        private static final AtomicLong SEQ = new AtomicLong(0);

        AuditLogs() {
            super(AuditLog::getId,
                    (e, id) -> setIdLong(e, id), SEQ::incrementAndGet);
        }

        List<AuditLog> byAction(String action) {
            return store.values().stream()
                    .filter(a -> action.equals(a.getAction())).toList();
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
        public List<AuditLog> findByIdGreaterThanOrderByIdAsc(Long cursor) {
            return List.of();
        }

        @Override
        public List<AuditLog> findByActionAndIdGreaterThanOrderByIdAsc(String action, Long cursor) {
            return List.of();
        }

        @Override
        public Optional<AuditLog> findTopByOrderByIdDesc() {
            return Optional.empty();
        }
    }
}
