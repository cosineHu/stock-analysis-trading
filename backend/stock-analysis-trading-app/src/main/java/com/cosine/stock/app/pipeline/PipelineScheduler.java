package com.cosine.stock.app.pipeline;

import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.TradingDayProbe;
import com.cosine.stock.domain.market.TradingDayVerdict;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 盘前盘后管道调度（票15）。风格与 IntradayQuotePoller 一致：
 * 自管单线程 ScheduledExecutorService + fixedDelay，不依赖全局 @EnableScheduling。
 *
 * <p>时机口径（不引入精确 cron）：每 checkIntervalSec（默认 60s）检查一次，
 * 北京时间到达窗口起点（盘前 09:00 / 盘后 15:30，可配）且当日该任务
 * 未 SUCCEEDED → 触发（幂等认领在 PipelineJobRunner，窗口内失败下轮自动续跑，
 * 崩溃重启后 RUNNING 残留已在启动时标 FAILED → 同样可续跑）。
 * 非交易日（探针 NOT_TRADING）不触发。
 */
@Component
public class PipelineScheduler {

    private static final Logger log = LoggerFactory.getLogger(PipelineScheduler.class);

    private final PipelineJobRunner runner;
    private final PipelineJobStore jobStore;
    private final RealtimeProperties properties;
    private final Clock clock;
    private final Optional<TradingDayProbe> tradingDayProbe;

    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean ticking = new AtomicBoolean();
    private volatile ScheduledExecutorService scheduler;

    public PipelineScheduler(PipelineJobRunner runner, PipelineJobStore jobStore,
                             RealtimeProperties properties, Clock clock,
                             Optional<TradingDayProbe> tradingDayProbe) {
        this.runner = runner;
        this.jobStore = jobStore;
        this.properties = properties;
        this.clock = clock;
        this.tradingDayProbe = tradingDayProbe;
    }

    @PostConstruct
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        // 仅回收 lease 超时的 RUNNING 行；其它实例仍在工作的任务会持续更新 heartbeat。
        int interrupted = jobStore.markInterruptedRunningFailed(PipelineJobRunner.JOB_LEASE_TIMEOUT);
        if (interrupted > 0) {
            log.warn("pipeline restart recovery: marked {} RUNNING job(s) FAILED (interrupted by restart)",
                    interrupted);
        }
        if (!properties.getPipeline().isEnabled()) {
            log.info("market pipeline scheduler disabled (app.pipeline.enabled=false)");
            return;
        }
        long intervalSec = Math.max(1, properties.getPipeline().getCheckIntervalSec());
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "market-pipeline-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::tickSafe, intervalSec, intervalSec, TimeUnit.SECONDS);
        log.info("market pipeline scheduler started: checkInterval={}s preMarketStart={} postMarketStart={}",
                intervalSec, properties.getPipeline().getPreMarketStart(),
                properties.getPipeline().getPostMarketStart());
    }

    void tickSafe() {
        if (!ticking.compareAndSet(false, true)) {
            return;
        }
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("pipeline schedule tick failed (will retry next interval): {}", e.getMessage());
        } finally {
            ticking.set(false);
        }
    }

    /** 单轮窗口检查：到窗 + 当日未 SUCCEEDED + 交易日 → 触发对应管道。 */
    public void runOnce() {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(MarketSessions.CN_TZ);
        if (isKnownNotTradingDay(now)) {
            return;
        }
        LocalDate today = now.toLocalDate();
        if (!now.toLocalTime().isBefore(properties.getPipeline().getPostMarketStart())) {
            runIfNotSucceeded(PostMarketPipeline.NAME, today);
        } else if (!now.toLocalTime().isBefore(properties.getPipeline().getPreMarketStart())) {
            runIfNotSucceeded(PreMarketPipeline.NAME, today);
        }
    }

    private void runIfNotSucceeded(String jobName, LocalDate today) {
        runner.run(jobName, false);   // claim 内部完成「已 SUCCEEDED 跳过」幂等判定
    }

    private boolean isKnownNotTradingDay(ZonedDateTime now) {
        TradingDayProbe probe = tradingDayProbe.orElse(null);
        if (probe == null) {
            return now.getDayOfWeek().getValue() >= 6;
        }
        try {
            return probe.isTradingDay() == TradingDayVerdict.NOT_TRADING;
        } catch (RuntimeException e) {
            return now.getDayOfWeek().getValue() >= 6;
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

    public boolean isRunning() {
        return scheduler != null && !scheduler.isShutdown();
    }
}
