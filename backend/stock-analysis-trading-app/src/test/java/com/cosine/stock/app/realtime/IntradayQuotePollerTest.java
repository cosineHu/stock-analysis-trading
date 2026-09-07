package com.cosine.stock.app.realtime;

import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 轮询任务全局单例（票12 AC1）：多次触发调度不产生并发重复实例；
 * 交易时段门控（周末/盘外不拉）；单轮失败不杀任务。
 */
class IntradayQuotePollerTest {

    static final Clock WEEKEND_CN = Clock.fixed(
            Instant.parse("2026-09-05T02:00:00Z"), ZoneId.of("UTC"));   // 北京周六 10:00
    static final Clock TRADING_CN = Clock.fixed(
            Instant.parse("2026-09-07T02:00:00Z"), ZoneId.of("UTC"));   // 北京周一 10:00

    SnapshotQuote quote(String symbol) {
        return new SnapshotQuote(symbol, null, 10.0, 9.5, 9.8, 10.1, 9.7, 100.0, 1000.0, 5.26, 1767576660000L);
    }

    @Test
    void repeatedStartDoesNotDuplicateSchedule() {
        AtomicInteger fetches = new AtomicInteger();
        RealtimeProperties props = new RealtimeProperties();
        props.getPoll().setIntervalSec(3600); // 不实际触发定时轮
        IntradayQuotePoller poller = new IntradayQuotePoller(
                symbols -> { fetches.incrementAndGet(); return List.of(); },
                new SnapshotCache(Clock.systemUTC()), java.util.Optional.empty(), props, WEEKEND_CN);

        poller.start();
        poller.start();
        poller.start();

        assertThat(poller.scheduleCount()).isEqualTo(1);   // 单例守卫：重复调度只登记一次
        assertThat(poller.isRunning()).isTrue();
        poller.stop();
        assertThat(poller.isRunning()).isFalse();
    }

    @Test
    void concurrentTicksNeverOverlapFetch() throws Exception {
        int threads = 8;
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        AtomicInteger fetches = new AtomicInteger();

        IntradayQuotePoller poller = new IntradayQuotePoller(symbols -> {
            fetches.incrementAndGet();
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            concurrent.decrementAndGet();
            return List.of(quote("600519.SH"));
        }, new SnapshotCache(Clock.systemUTC()), java.util.Optional.empty(),
                new RealtimeProperties(), TRADING_CN);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new java.util.ArrayList<>();
            // 其余线程须在持锁轮次结束前完成 tickSafe（否则释放后晚到线程可再次进入——
            // fixedDelay 语义下调度面不会出现，这里消除提交时序不确定性）
            CountDownLatch othersDone = new CountDownLatch(threads - 1);
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    try {
                        poller.tickSafe();
                    } finally {
                        othersDone.countDown();
                    }
                }));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(othersDone.await(5, TimeUnit.SECONDS)).isTrue();   // 7 个跳过线程已返回
            release.countDown();
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            // CAS 双重守卫：并行触发 8 次仅 1 次进入拉取（其余跳过本轮）
            assertThat(fetches.get()).isEqualTo(1);
            assertThat(maxConcurrent.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void tradingHoursGateSkipsFetchOutsideSession() {
        AtomicInteger fetches = new AtomicInteger();
        RealtimeProperties props = new RealtimeProperties();
        props.getPoll().setTradingHoursGate(true);
        IntradayQuotePoller poller = new IntradayQuotePoller(symbols -> {
            fetches.incrementAndGet();
            return List.of(quote("600519.SH"));
        }, new SnapshotCache(Clock.systemUTC()), java.util.Optional.empty(), props, WEEKEND_CN);

        poller.tickSafe();
        assertThat(fetches.get()).isZero();                 // 周末门控：不回源
        assertThat(poller.isTradingHoursNow()).isFalse();
    }

    @Test
    void runOnceCachesQuotesPushesAndSurvivesFailure() {
        java.util.List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        SnapshotCache cache = new SnapshotCache(Clock.systemUTC());
        RealtimeProperties props = new RealtimeProperties();
        props.getPoll().setTradingHoursGate(false);
        IntradayQuotePoller poller = new IntradayQuotePoller(
                symbols -> List.of(quote("600519.SH"), quote("000001.SZ")),
                cache, java.util.Optional.of(quotes -> events.add("quotes_updated")), props, WEEKEND_CN);

        assertThat(poller.runOnce()).hasSize(2);
        assertThat(cache.size()).isEqualTo(2);
        assertThat(cache.quoteAgeMs()).isNotNull();
        assertThat(events).hasSize(1);                      // 广播已推给订阅通道

        // 单轮失败：runOnce 抛出（HTTP refresh 透传），tickSafe 吞掉并保住调度
        IntradayQuotePoller failing = new IntradayQuotePoller(symbols -> {
            throw new IllegalStateException("upstream down");
        }, cache, java.util.Optional.empty(), props, WEEKEND_CN);
        failing.tickSafe();                                  // 不抛即通过
        assertThat(failing.tickCount()).isEqualTo(1);
    }

    @Test
    void tickListenersNotifiedAfterSnapshotRefreshOnly() {
        // 票 M3-05：轮询节拍监听（评估引擎挂「快照更新后评估」钩子，app→app）
        AtomicInteger notified = new AtomicInteger();
        AtomicInteger broken = new AtomicInteger();
        SnapshotCache cache = new SnapshotCache(Clock.systemUTC());
        RealtimeProperties props = new RealtimeProperties();
        props.getPoll().setTradingHoursGate(false);
        IntradayQuotePoller poller = new IntradayQuotePoller(
                symbols -> List.of(quote("600519.SH")),
                cache, java.util.Optional.empty(), props, WEEKEND_CN,
                java.util.Optional.empty(),
                java.util.List.of(notified::incrementAndGet,
                        () -> {
                            broken.incrementAndGet();
                            throw new IllegalStateException("listener boom");
                        }));

        // 快照成功落缓存 → 监听者逐个回调（单监听异常被隔离，不影响其余监听者）
        assertThat(poller.runOnce()).hasSize(1);
        assertThat(notified.get()).isEqualTo(1);
        assertThat(broken.get()).isEqualTo(1);

        // 空快照轮（上游无数据）不回调——没有新数据就没有新判定
        IntradayQuotePoller empty = new IntradayQuotePoller(
                symbols -> List.of(), cache, java.util.Optional.empty(), props, WEEKEND_CN,
                java.util.Optional.empty(), java.util.List.of(notified::incrementAndGet));
        assertThat(empty.runOnce()).isEmpty();
        assertThat(notified.get()).isEqualTo(1);
    }
}
