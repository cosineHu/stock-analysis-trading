package com.cosine.stock.app.notify.executor;

import org.springframework.data.repository.CrudRepository;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通知域单测共享内存仓储：完整实现 CrudRepository 抽象面（Spring Data 4 全抽象方法），
 * 派生查询由子类覆盖。
 */
class InMemoryRepo<T, ID> implements CrudRepository<T, ID> {

    final Map<ID, T> store = new LinkedHashMap<>();
    private final Function<T, ID> idOf;
    private final BiConsumer<T, ID> idSetter;   // 可空：无自增需求时省略
    private final Supplier<ID> idGen;           // 可空：save 时自动补 id
    private final AtomicLong seq = new AtomicLong(0);

    InMemoryRepo(Function<T, ID> idOf, BiConsumer<T, ID> idSetter, Supplier<ID> idGen) {
        this.idOf = idOf;
        this.idSetter = idSetter;
        this.idGen = idGen;
    }

    long nextSeq() {
        return seq.incrementAndGet();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <S extends T> S save(S entity) {
        ID id = idOf.apply(entity);
        if (id == null && idSetter != null && idGen != null) {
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
        for (Iterator<? extends T> it = entities.iterator(); it.hasNext(); ) {
            delete(it.next());
        }
    }

    @Override
    public void deleteAll() {
        store.clear();
    }
}
