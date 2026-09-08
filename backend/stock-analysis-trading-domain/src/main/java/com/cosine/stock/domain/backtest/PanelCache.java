package com.cosine.stock.domain.backtest;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 面板缓存：LRU + TTL + single-flight（移植 TSP engine.py {@code PanelCache} 语义）。
 *
 * <ul>
 *   <li><b>LRU</b>：容量 {@code maxSize}，命中即移至队尾，超容逐出队头（最久未用）；</li>
 *   <li><b>TTL</b>：单调时钟计龄（TSP {@code time.monotonic()}），过期条目丢弃重算；</li>
 *   <li><b>single-flight</b>：同 key 并发 miss 只放一个 leader 真算，其余登记为跟随者
 *       等待复用（消除缓存踩踏）；compute 在锁外执行（不同 key 仍可并发）；</li>
 *   <li><b>失败不缓存</b>：leader 异常时摘除 inflight 让后续请求重试，异常透传给
 *       已在等的跟随者——{@code RuntimeException} 与 {@code Error} 一并覆盖
 *       （TSP {@code except BaseException} 同语义；只摘前者会让 Error 后的同 key
 *       请求永久阻塞在等待上）。</li>
 * </ul>
 *
 * <p>轻量遥测对齐 TSP {@code stats()}：真实构建次数/耗时（只计 leader）与命中/
 * 跟随复用次数（失败 flight 的等待者也计入 reuse——TSP 计数口径同位）。纯内存、
 * 无 IO；值类型由调用方参数化（面板/矩阵均可）。锁为 {@link ReentrantLock}
 * （§12.7 领域代码规范；临界区均为纯内存短段，等待在锁外）。
 */
public final class PanelCache<V> {

    private static final class Entry<V> {
        final V value;
        final long ts;

        Entry(V value, long ts) {
            this.value = value;
            this.ts = ts;
        }
    }

    private final int maxSize;
    private final long ttlNanos;
    private final LongSupplier clock;
    private final ReentrantLock lock = new ReentrantLock();
    /** access-order 语义靠「命中即删再插回队尾」表达（LinkedHashMap accessOrder 亦可）。 */
    private final Map<String, Entry<V>> cache = new LinkedHashMap<>();
    private final Map<String, CompletableFuture<V>> inflight = new HashMap<>();
    private long computeCount;
    private long hitCount;
    private long reuseCount;
    private long computeNanos;

    /** TSP 默认档：容量 2、TTL 180 秒。 */
    public PanelCache() {
        this(2, 180_000L);
    }

    public PanelCache(int maxSize, long ttlMillis) {
        this(maxSize, ttlMillis, System::nanoTime);
    }

    /** 可注入时钟（测试 TTL 过期用；单调纳秒语义）。 */
    PanelCache(int maxSize, long ttlMillis, LongSupplier clock) {
        if (maxSize < 1) {
            throw new IllegalArgumentException("maxSize must be >= 1: " + maxSize);
        }
        if (ttlMillis < 0) {
            throw new IllegalArgumentException("ttlMillis must be >= 0: " + ttlMillis);
        }
        this.maxSize = maxSize;
        this.ttlNanos = ttlMillis * 1_000_000L;
        this.clock = clock;
    }

    /**
     * 取值或构建：命中（未过期）直接返回并刷新 LRU 序；过期丢弃重算；miss 时
     * single-flight 合并同 key 并发请求为一次 {@code computeFn}。
     */
    public V getOrCompute(String key, Supplier<V> computeFn) {
        if (key == null || computeFn == null) {
            throw new IllegalArgumentException("key and computeFn are required");
        }
        long now = clock.getAsLong();
        CompletableFuture<V> flight;
        boolean leader;
        lock.lock();
        try {
            Entry<V> entry = cache.get(key);
            if (entry != null) {
                if (now - entry.ts < ttlNanos) {
                    cache.remove(key);
                    cache.put(key, entry); // LRU touch：移至队尾
                    hitCount++;
                    return entry.value;
                }
                cache.remove(key); // 过期，丢弃后重算
            }
            flight = inflight.get(key);
            leader = flight == null;
            if (leader) {
                flight = new CompletableFuture<>();
                inflight.put(key, flight);
            }
        } finally {
            lock.unlock();
        }
        if (!leader) {
            // 跟随者：等 leader 算完直接复用，不重复构建
            try {
                return flight.join();
            } catch (CompletionException e) {
                throw unwrap(e);
            } finally {
                lock.lock();
                try {
                    reuseCount++;
                } finally {
                    lock.unlock();
                }
            }
        }
        // leader：compute 放锁外（不同 key 仍可并发）
        long start = clock.getAsLong();
        V value;
        try {
            value = computeFn.get();
        } catch (RuntimeException | Error e) {
            // 失败不缓存（Error 路径同样摘除——否则后续同 key 请求永久阻塞在 join）
            lock.lock();
            try {
                computeCount++;
                computeNanos += clock.getAsLong() - start;
                inflight.remove(key);
            } finally {
                lock.unlock();
            }
            flight.completeExceptionally(e);
            throw e;
        }
        lock.lock();
        try {
            computeCount++;
            computeNanos += clock.getAsLong() - start;
            cache.put(key, new Entry<>(value, now)); // TSP：ts 取请求起点单调时钟
            while (cache.size() > maxSize) {
                evictEldest();
            }
            inflight.remove(key);
        } finally {
            lock.unlock();
        }
        flight.complete(value);
        return value;
    }

    /** 遥测快照（区间 IO 开销 = 首尾快照差）。 */
    public Stats stats() {
        lock.lock();
        try {
            return new Stats(computeCount, hitCount, reuseCount, computeNanos / 1_000_000.0);
        } finally {
            lock.unlock();
        }
    }

    /** 当前缓存条目数（测试观测用）。 */
    public int size() {
        lock.lock();
        try {
            return cache.size();
        } finally {
            lock.unlock();
        }
    }

    private void evictEldest() {
        String eldest = cache.keySet().iterator().next();
        cache.remove(eldest);
    }

    private static RuntimeException unwrap(CompletionException e) {
        if (e.getCause() instanceof Error err) {
            throw err;   // Error 原样上抛（不再包一层 CompletionException）
        }
        return e.getCause() instanceof RuntimeException re ? re : e;
    }

    /** 遥测（compute_count/hit_count/reuse_count/compute_millis）。 */
    public record Stats(long computeCount, long hitCount, long reuseCount, double computeMillis) {
    }
}
