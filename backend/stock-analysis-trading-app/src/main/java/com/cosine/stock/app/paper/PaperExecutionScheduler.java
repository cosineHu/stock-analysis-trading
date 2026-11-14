package com.cosine.stock.app.paper;

import com.cosine.stock.client.util.SafeEcho;

import jakarta.annotation.PreDestroy;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 执行通道 15s tick 调度器（票04；对偶上游 routes.py lifespan + 15s worker）：
 * ScheduledExecutor 固定延迟 + CAS 防重入 + 单 worker 旗（多实例跨进程租约
 * 不做——spec 偏差登记）；@PreDestroy 置 stopping 并等在跑 tick 收尾（tick
 * 内每次提交订单前复检 stopping——慢计算后停机不下单）。交易日判定由
 * tick 内 TradingDayProbe/门序承担（周末/节假日 tick 空转即跳过）。
 */
@Component
public class PaperExecutionScheduler {

    private static final Logger log = LoggerFactory.getLogger(PaperExecutionScheduler.class);
    private static final long INTERVAL_SECONDS = 15;

    private final PaperExecutionTickExe tickExe;
    private final ScheduledExecutorService worker;
    private final AtomicBoolean ticking = new AtomicBoolean();
    private volatile boolean started;

    public PaperExecutionScheduler(PaperExecutionTickExe tickExe) {
        this.tickExe = tickExe;
        this.worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "paper-execution");
            t.setDaemon(true);
            return t;
        });
    }

    /** 启动 tick 循环（装配即启动——上游 lifespan 对偶；重复调用幂等）。 */
    @jakarta.annotation.PostConstruct
    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        worker.scheduleWithFixedDelay(this::runOnce, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
        log.info("paper-execution worker started (interval {}s)", INTERVAL_SECONDS);
    }

    private void runOnce() {
        if (!ticking.compareAndSet(false, true)) {
            return;   // 上一轮未结束——跳过本轮（防重入；并发提交仍由 token 去重兜底）
        }
        try {
            tickExe.tick();
        } catch (Exception e) {
            log.warn("paper-execution tick failed: {}",
                    SafeEcho.sanitize(e.toString()));
        } finally {
            ticking.set(false);
        }
    }

    public boolean isRunning() {
        return started;
    }

    @PreDestroy
    void shutdown() {
        tickExe.stop();
        worker.shutdownNow();
    }
}
