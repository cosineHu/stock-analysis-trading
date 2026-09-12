package com.cosine.stock.app.common;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 时钟可注入的 TTL 备忘（架构巡检 C6 归一，2026-09-11）：单槽与分 key 两变体。
 * 此前三域各自手写 {@code CacheLine}——upstream volatile 单槽 + synchronized、
 * heatmap CHM 双检、earnings 非线程安全 LinkedHashMap + size&gt;64 全清（雪崩点：
 * 清空瞬间 31 天 × 上游分页全部重打）——并发策略三样、TTL 边界全部直读
 * {@code System.currentTimeMillis()} 不可测。本类收敛后时钟一律构造注入
 * （Spring 全局 {@code Clock} bean），过期边界用可变时钟逐毫秒断言。
 *
 * <p>失败语义：loader 抛错即抛错、不缓存（与三处原行为一致——各域降级语义在
 * loader 内部消化为 degraded 视图后再入缓存）。
 */
public final class TtlMemo {

    private TtlMemo() {
    }

    private record Slot<V>(V value, long builtAt) {
    }

    /** 单槽变体（聚合面缓存；get 同步重建，refresh 强失效——upstream POST /refresh 面）。 */
    public static final class Single<V> {

        private final long ttlMillis;
        private final Clock clock;
        private volatile Slot<V> slot;

        public Single(long ttlMillis, Clock clock) {
            this.ttlMillis = ttlMillis;
            this.clock = clock;
        }

        /** TTL 内命中；否则同步重建（并发调用串行——与原 volatile+synchronized 同口径）。 */
        public synchronized V get(Supplier<V> loader) {
            Slot<V> slot = this.slot;
            if (slot != null && clock.millis() - slot.builtAt() < ttlMillis) {
                return slot.value();
            }
            return rebuild(loader);
        }

        /** 强失效重建（管理面刷新按钮）。 */
        public synchronized V refresh(Supplier<V> loader) {
            return rebuild(loader);
        }

        private V rebuild(Supplier<V> loader) {
            V value = loader.get();
            slot = new Slot<>(value, clock.millis());
            return value;
        }
    }

    /** 分 key 变体（tag/日期维度；compute 双检重建 + 上限驱逐）。 */
    public static final class Keyed<K, V> {

        private final long ttlMillis;
        private final Clock clock;
        private final int maxKeys;
        private final Map<K, Slot<V>> slots = new ConcurrentHashMap<>();

        public Keyed(long ttlMillis, Clock clock) {
            this(ttlMillis, clock, Integer.MAX_VALUE);
        }

        /** maxKeys 上限守卫：先逐过期行，仍超限再全清（有界，且消除无差别雪崩面）。 */
        public Keyed(long ttlMillis, Clock clock, int maxKeys) {
            this.ttlMillis = ttlMillis;
            this.clock = clock;
            this.maxKeys = maxKeys;
        }

        /** TTL 内命中该 key；否则双检重建（等锁期间他线程已建则直接取用）。 */
        public V get(K key, Function<K, V> loader) {
            long now = clock.millis();
            Slot<V> slot = slots.get(key);
            if (slot != null && now - slot.builtAt() < ttlMillis) {
                return slot.value();
            }
            evictIfNeeded(now);
            return slots.compute(key, (k, existing) ->
                    (existing != null && now - existing.builtAt() < ttlMillis)
                            ? existing
                            : new Slot<>(loader.apply(k), now)).value();
        }

        /** 全清失效（refresh-cache 类管理面按钮；下次 get 全部重建）。 */
        public void clear() {
            slots.clear();
        }

        private void evictIfNeeded(long now) {
            if (slots.size() < maxKeys) {
                return;
            }
            slots.values().removeIf(s -> now - s.builtAt() >= ttlMillis);
            if (slots.size() >= maxKeys) {
                slots.clear();
            }
        }
    }
}
