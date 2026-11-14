package com.cosine.stock.app.realtime;

import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.realtime.executor.SnapshotFetcher;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.market.TradingDayProbe;
import com.cosine.stock.domain.market.TradingDayVerdict;
import com.cosine.stock.infrastructure.config.RealtimeProperties;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.time.Clock;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 盘中行情轮询全局单例（票12）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>单例守卫：{@code started} CAS + 单线程 ScheduledExecutor —— 多次触发调度
 *       （重复 start / 上下文刷新）不产生并发重复实例；{@code ticking} CAS 保证
 *       fixedDelay 语义之外再防一轮未结束又触发；</li>
 *   <li>不随用户数放大：全局一份任务、一份快照缓存，SSE 订阅者共享广播；</li>
 *   <li>门控：交易日近似口径（MarketSessions 工作日+连续竞价）；节假日探针
 *       探测端点属 15 号票，接入后替换 weekday 近似；</li>
 *   <li>失败容忍：单轮异常只记日志，调度不中断（盘中上游抖动不该杀掉任务）。</li>
 * </ul>
 */
@Component
public class IntradayQuotePoller {

    private static final Logger log = LoggerFactory.getLogger(IntradayQuotePoller.class);

    private final SnapshotFetcher fetcher;
    private final SnapshotCache cache;
    private final QuotePushPort push;
    private final RealtimeProperties properties;
    private final Clock clock;
    private final Optional<TradingDayProbe> tradingDayProbe;
    /** 轮询节拍监听（票 M3-05：监控评估引擎挂「快照更新后评估」钩子；app→app）。 */
    private final List<QuoteTickListener> tickListeners;

    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean ticking = new AtomicBoolean();
    private final AtomicInteger scheduleCount = new AtomicInteger();
    private final AtomicLong tickCount = new AtomicLong();
    private final AtomicLong fetchCount = new AtomicLong();
    private volatile ScheduledExecutorService scheduler;

    public IntradayQuotePoller(SnapshotFetcher fetcher, SnapshotCache cache,
                               Optional<QuotePushPort> push, RealtimeProperties properties, Clock clock) {
        this(fetcher, cache, push, properties, clock, Optional.empty());
    }

    /** 票15：注入交易日探针后，NOT_TRADING（节假日）在周几近似之上剔除轮询。 */
    public IntradayQuotePoller(SnapshotFetcher fetcher, SnapshotCache cache,
                               Optional<QuotePushPort> push, RealtimeProperties properties,
                               Clock clock, Optional<TradingDayProbe> tradingDayProbe) {
        this(fetcher, cache, push, properties, clock, tradingDayProbe, List.of());
    }

    /** 票 M3-05：完整装配（探针 + 轮询节拍监听者；无监听者为既有形态）。 */
    @Autowired
    public IntradayQuotePoller(SnapshotFetcher fetcher, SnapshotCache cache,
                               Optional<QuotePushPort> push, RealtimeProperties properties,
                               Clock clock, Optional<TradingDayProbe> tradingDayProbe,
                               List<QuoteTickListener> tickListeners) {
        this.fetcher = fetcher;
        this.cache = cache;
        this.push = push.orElse(quotes -> { });
        this.properties = properties;
        this.clock = clock;
        this.tradingDayProbe = tradingDayProbe;
        this.tickListeners = tickListeners == null ? List.of() : List.copyOf(tickListeners);
    }

    @PostConstruct
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return; // 单例守卫：重复触发不产生第二个调度实例
        }
        scheduleCount.incrementAndGet();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "intraday-quote-poller");
            t.setDaemon(true);
            return t;
        });
        long intervalSec = Math.max(1, properties.getPoll().getIntervalSec());
        scheduler.scheduleWithFixedDelay(this::tickSafe, intervalSec, intervalSec, TimeUnit.SECONDS);
        log.info("intraday quote poller started: interval={}s symbols={}",
                intervalSec, properties.getPoll().getSymbols());
    }

    /** 幂等手动触发（POST /api/intraday/refresh）：返回本轮快照。 */
    public List<SnapshotQuote> runOnce() {
        fetchCount.incrementAndGet();
        List<SnapshotQuote> quotes = fetcher.fetch(properties.getPoll().getSymbols());
        if (!quotes.isEmpty()) {
            cache.replaceAll(quotes);
            push.pushQuotesUpdated(cache.rows());
            notifyTickListeners();
        }
        return quotes;
    }

    /** 节拍回调（票 M3-05）：监听者异常逐个隔离，不拖垮轮询与其余监听者。 */
    private void notifyTickListeners() {
        for (QuoteTickListener listener : tickListeners) {
            try {
                listener.onQuoteTick();
            } catch (RuntimeException e) {
                log.warn("quote tick listener failed (poll continues): {}", e.getMessage());
            }
        }
    }

    void tickSafe() {
        if (!ticking.compareAndSet(false, true)) {
            return; // 上一轮未结束：跳过本轮（不排队）
        }
        try {
            tickCount.incrementAndGet();
            if (isGatedOff()) {
                return;
            }
            runOnce();
        } catch (RuntimeException e) {
            log.warn("intraday poll tick failed (will retry next interval): {}", e.getMessage());
        } finally {
            ticking.set(false);
        }
    }

    private boolean isGatedOff() {
        if (!properties.getPoll().isTradingHoursGate()) {
            return false;
        }
        ZonedDateTime now = ZonedDateTime.now(clock);
        if (isKnownNotTradingDay()) {
            return true;   // 权威判定休市：不轮询（探针仅用于降档）
        }
        // TRADING / UNKNOWN / 探针不可用：维持周几近似 + 连续竞价口径；
        // 竞价窗口（09:15–09:30）同样放行——竞价落定专项轮的节拍依赖（票 M3-05）
        return !(MarketSessions.isContinuousSession(now.withZoneSameInstant(MarketSessions.CN_TZ))
                || MarketSessions.isCallAuctionSession(now.withZoneSameInstant(MarketSessions.CN_TZ)));
    }

    /** 节假日探针（票15 接入）：仅 NOT_TRADING 剔除；UNKNOWN 保持原行为不阻塞。 */
    private boolean isKnownNotTradingDay() {
        if (!properties.getPoll().isTradingDayProbe()) {
            return false;
        }
        TradingDayProbe probe = tradingDayProbe.orElse(null);
        if (probe == null) {
            return false;
        }
        try {
            return probe.isTradingDay() == TradingDayVerdict.NOT_TRADING;
        } catch (RuntimeException e) {
            log.warn("trading day probe failed (weekday approximation stays): {}", e.getMessage());
            return false;
        }
    }

    @PreDestroy
    public void stop() {
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            s.shutdownNow();
        }
        started.set(false);
    }

    // ---------------- 观测（/api/intraday/status + 单测可见） ----------------

    public boolean isRunning() {
        return started.get() && scheduler != null && !scheduler.isShutdown();
    }

    /** 调度实例计数：正常恒为 1（单例守卫可观测断言点）。 */
    public int scheduleCount() {
        return scheduleCount.get();
    }

    public long tickCount() {
        return tickCount.get();
    }

    public long fetchCount() {
        return fetchCount.get();
    }

    public boolean isTradingHoursNow() {
        return !isGatedOff();
    }
}
