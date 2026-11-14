package com.cosine.stock.domain.backtest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PanelCache 语义（TSP engine.py PanelCache 移植面的单元证据）：
 * LRU 容量逐出 + TTL 过期重建 + single-flight 并发同参只构建一次 + 失败不缓存。
 */
class PanelCacheTest {

    /** 可控单调时钟（纳秒）。 */
    private static final class MutableClock implements LongSupplier {
        private final AtomicLong now = new AtomicLong();

        void advanceNanos(long delta) {
            now.addAndGet(delta);
        }

        @Override
        public long getAsLong() {
            return now.get();
        }
    }

    @Test
    void hitWithinTtlDoesNotRecompute() {
        MutableClock clock = new MutableClock();
        PanelCache<String> cache = new PanelCache<>(2, 100, clock);
        AtomicInteger computes = new AtomicInteger();
        assertThat(cache.getOrCompute("k", () -> "v" + computes.incrementAndGet())).isEqualTo("v1");
        clock.advanceNanos(99_999_999L); // < 100ms
        assertThat(cache.getOrCompute("k", () -> "v" + computes.incrementAndGet())).isEqualTo("v1");
        assertThat(cache.stats().computeCount()).isEqualTo(1);
        assertThat(cache.stats().hitCount()).isEqualTo(1);
    }

    @Test
    void expiredEntryIsRebuilt() {
        MutableClock clock = new MutableClock();
        PanelCache<String> cache = new PanelCache<>(2, 100, clock);
        AtomicInteger computes = new AtomicInteger();
        cache.getOrCompute("k", () -> "v" + computes.incrementAndGet());
        clock.advanceNanos(100_000_000L); // ≥ TTL → 过期丢弃重算
        assertThat(cache.getOrCompute("k", () -> "v" + computes.incrementAndGet())).isEqualTo("v2");
        assertThat(cache.stats().computeCount()).isEqualTo(2);
        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    void lruEvictsLeastRecentlyUsed() {
        MutableClock clock = new MutableClock();
        PanelCache<String> cache = new PanelCache<>(2, 1_000_000, clock);
        cache.getOrCompute("a", () -> "A");
        cache.getOrCompute("b", () -> "B");
        cache.getOrCompute("a", () -> "A"); // touch a → b 变最久未用
        cache.getOrCompute("c", () -> "C"); // 逐出 b
        assertThat(cache.size()).isEqualTo(2);
        assertThat(cache.getOrCompute("a", () -> "A2")).isEqualTo("A");     // a 未被逐出、命中
        assertThat(cache.getOrCompute("b", () -> "B2")).isEqualTo("B2");   // b 已被逐出、重建
        assertThat(cache.stats().computeCount()).isEqualTo(4);
    }

    @Test
    void singleFlightMergesConcurrentSameKeyRequests() throws Exception {
        MutableClock clock = new MutableClock();
        PanelCache<String> cache = new PanelCache<>(2, 1_000_000, clock);
        AtomicInteger computes = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch followersStarted = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        int followers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(followers + 1);
        try {
            Future<String> leader = pool.submit(() -> cache.getOrCompute("k", () -> {
                computes.incrementAndGet();
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "computed";
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            List<Future<String>> followerFutures = new ArrayList<>();
            for (int i = 0; i < followers; i++) {
                followerFutures.add(pool.submit(() -> {
                    followersStarted.countDown(); // 先标记已调度，再进缓存入口
                    return cache.getOrCompute("k", () -> {
                        computes.incrementAndGet();
                        return "should-not-compute";
                    });
                }));
            }
            assertThat(followersStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50); // 偏向：跟随者已过 inflight 登记（理论上仍允许后到）
            release.countDown();
            for (Future<String> follower : followerFutures) {
                assertThat(follower.get(5, TimeUnit.SECONDS)).isEqualTo("computed");
            }
            assertThat(leader.get(5, TimeUnit.SECONDS)).isEqualTo("computed");
            assertThat(computes.get()).isEqualTo(1); // 同参并发合并为一次构建（核心语义）
            // 跟随者要么在 leader 完成前登记（reuse），要么命中刚写入的缓存（hit）——
            // 两者都证明没有重复构建
            PanelCache.Stats stats = cache.stats();
            assertThat(stats.reuseCount() + stats.hitCount()).isEqualTo(followers);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void failureIsNotCachedAndRetried() {
        MutableClock clock = new MutableClock();
        PanelCache<String> cache = new PanelCache<>(2, 1_000_000, clock);
        AtomicInteger attempts = new AtomicInteger();
        assertThatThrownBy(() -> cache.getOrCompute("k", () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(cache.size()).isEqualTo(0);
        assertThat(cache.getOrCompute("k", () -> "ok")).isEqualTo("ok"); // 失败后可重试
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void errorsAreNotCachedAndDoNotBlockRetries() {
        // Error 路径同样摘除 inflight（审查 S1 回归）：只摘 RuntimeException 会让
        // Error 后的同 key 请求永久阻塞在 join()
        MutableClock clock = new MutableClock();
        PanelCache<String> cache = new PanelCache<>(2, 1_000_000, clock);
        AtomicInteger attempts = new AtomicInteger();
        assertThatThrownBy(() -> cache.getOrCompute("k", () -> {
            attempts.incrementAndGet();
            throw new OutOfMemoryError("boom");
        })).isInstanceOf(OutOfMemoryError.class);
        assertThat(cache.size()).isEqualTo(0);
        assertThat(cache.getOrCompute("k", () -> "ok")).isEqualTo("ok"); // 重建而非阻塞
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void followersReceiveLeaderFailure() throws Exception {
        MutableClock clock = new MutableClock();
        PanelCache<String> cache = new PanelCache<>(2, 1_000_000, clock);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch followerStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> leader = pool.submit(() -> cache.getOrCompute("k", () -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("boom");
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // 跟随者的 computeFn 同样抛错：即使因调度迟到而升级为新 leader，断言仍成立
            Future<String> follower = pool.submit(() -> {
                followerStarted.countDown();
                return cache.getOrCompute("k", () -> {
                    throw new IllegalStateException("boom-late");
                });
            });
            assertThat(followerStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50); // 偏向：跟随者已登记 inflight
            release.countDown();
            assertThatThrownBy(() -> leader.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> follower.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class);
            // 失败不缓存：至少 leader 一次真实构建计入；inflight 已摘除
            assertThat(cache.stats().computeCount()).isGreaterThanOrEqualTo(1);
            assertThat(cache.size()).isEqualTo(0);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void telemetryCountsLeadersOnly() {
        MutableClock clock = new MutableClock();
        PanelCache<String> cache = new PanelCache<>(1, 1_000_000, clock);
        cache.getOrCompute("a", () -> "A");
        cache.getOrCompute("a", () -> "A");  // hit
        cache.getOrCompute("b", () -> "B");  // 逐出 a
        cache.getOrCompute("a", () -> "A2"); // miss（重建）
        PanelCache.Stats stats = cache.stats();
        assertThat(stats.computeCount()).isEqualTo(3);
        assertThat(stats.hitCount()).isEqualTo(1);
        assertThat(stats.reuseCount()).isEqualTo(0);
        assertThat(stats.computeMillis()).isGreaterThanOrEqualTo(0.0);
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new PanelCache<>(0, 1000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PanelCache<>(2, -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
