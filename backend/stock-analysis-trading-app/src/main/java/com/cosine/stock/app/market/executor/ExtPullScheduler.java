package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ExtDataStore;

import jakarta.annotation.PreDestroy;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 扩展数据定时拉取调度器（上游 services/ext_pull.py PullScheduler 的 Java 形态）：
 * 为每个 {@code pull.enabled=true} 的配置维护一个后台任务。
 *
 * <p>两种模式（上游同语义）：
 * <ul>
 *   <li><b>间隔制</b>：每 {@code intervalSeconds()}（schedule_seconds 优先于
 *       schedule_minutes×60，下限 10s）拉一次当日；拉完才睡（同配置串行）；</li>
 *   <li><b>固定时刻</b>：schedule_time "HH:MM"（北京时间）按 period
 *       daily/weekly/monthly + schedule_day 计划日拉一次；trading_only 跳过周六日
 *       （法定节假日无法离线判定，仍按期尝试，拉取幂等失败仅记 last_status）；
 *       重启不重拉当天（last_run ≥ 当日目标即跳过，解析失败按未拉过——拉取幂等
 *       宁可重拉也不整天静默跳过）。</li>
 * </ul>
 *
 * <p>时间窗口（time_window_start/end "HH:MM"）：间隔制在窗口外跳过本次轮询
 * （支持跨午夜）；固定时刻不受窗口限制（时刻本身就是窗口的特化）。
 *
 * <p>线程模型：单 {@link ScheduledExecutorService} + 虚拟线程逐配置派发
 * （configure → refresh 即时生效，60s 分片轮询让改配置在一分钟内被外层重读）。
 * {@code app.extpull.scheduler.enabled=false} 关闭（FlowTest/容器测试防出站）。
 */
@Component
public class ExtPullScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExtPullScheduler.class);
    private static final ZoneId CN_TZ = ZoneId.of("Asia/Shanghai");
    /** 轮询分片：改配置/停用最长 1 分钟生效（上游 _DAILY_POLL_SECONDS 同值）。 */
    static final long POLL_SECONDS = 60;

    private final ExtDataStore store;
    private final ExtPullService pullService;
    private final boolean enabled;

    private ScheduledExecutorService executor;
    private final AtomicBoolean started = new AtomicBoolean(false);
    /** 单飞去重：运行中配置 id（防止上一次还没拉完又排下一轮）。 */
    private final Map<String, Boolean> running = new ConcurrentHashMap<>();

    public ExtPullScheduler(ExtDataStore store, ExtPullService pullService,
                            @Value("${app.extpull.scheduler.enabled:true}") boolean enabled) {
        this.store = store;
        this.pullService = pullService;
        this.enabled = enabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (!enabled || started.getAndSet(true)) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = Thread.ofVirtual().name("ext-pull-scheduler-", 0).unstarted(r);
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::tick, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
        log.info("ext pull scheduler started ({}s tick)", POLL_SECONDS);
    }

    @PreDestroy
    public synchronized void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** 配置保存后即时生效入口（controller PUT /pull 调用；轮询本身也会重读）。 */
    public void refresh() {
        // 单线程 tick 每分钟重读全部启用配置——显式 refresh 仅触发一次即时 tick
        if (executor != null && started.get()) {
            executor.execute(this::tick);
        }
    }

    /** 单次轮询：重读全部启用配置，到期的派虚拟线程拉取（单飞去重）。 */
    void tick() {
        if (!enabled) {
            return;
        }
        List<ExtDataStore.ExtConfigData> configs;
        try {
            configs = store.list();
        } catch (RuntimeException e) {
            log.warn("ext pull scheduler store read failed: {}", e.toString());
            return;
        }
        ZonedDateTime now = ZonedDateTime.now(CN_TZ);
        for (ExtDataStore.ExtConfigData config : configs) {
            try {
                ExtPullService.PullConfig pull = pullService.parsePull(config);
                if (!pull.enabled() || pull.url() == null || pull.url().isBlank()
                        || pull.fanout() || running.containsKey(config.id())) {
                    continue;
                }
                if (pull.scheduleTime() != null && !pull.scheduleTime().isBlank()) {
                    maybeRunScheduled(config, pull, now);
                } else {
                    maybeRunInterval(config, pull, now);
                }
            } catch (RuntimeException e) {
                log.warn("ext pull scheduler config {} failed: {}", config.id(), e.toString());
            }
        }
    }

    /** 间隔制：时间窗口内即拉（last_run 防抖交给幂等写盘——同日覆盖合并）。 */
    private void maybeRunInterval(ExtDataStore.ExtConfigData config,
                                  ExtPullService.PullConfig pull, ZonedDateTime now) {
        // 全量兜底例外（bf7766918）：窗口已过但今天的 full_pull_after 兜底还没跑 →
        // 放行一次窗口外补做（今天已兜过 → fullPullPending=false 恢复窗口闸）
        if (!inTimeWindow(pull, now) && !fullPullPending(pull, now)) {
            return;
        }
        dispatch(config);
    }

    /**
     * 今日全量兜底是否欠着（上游 _full_pull_due 同式）：配置了 since_param +
     * full_pull_after、兜底时刻已到，且今天尚未在兜底时刻后跑过。last_run 解析
     * 失败按欠着（拉取幂等，宁可重拉也不静默缺兜底）。
     */
    static boolean fullPullPending(ExtPullService.PullConfig pull, ZonedDateTime now) {
        if (pull.sinceParam() == null || pull.sinceParam().isBlank()
                || !pull.fullPullDue(now)) {
            return false;
        }
        String raw = pull.lastRun();
        if (raw == null || raw.isBlank()) {
            return true;
        }
        try {
            ZonedDateTime ran = ZonedDateTime.parse(raw).withZoneSameInstant(CN_TZ);
            LocalDate today = now.withZoneSameInstant(CN_TZ).toLocalDate();
            LocalTime fallback = LocalTime.parse(pull.fullPullAfter().trim());
            return ran.isBefore(today.atTime(fallback).atZone(CN_TZ));
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** 固定时刻：计划日 + 时刻已到 + 今日未跑过 → 拉一次。 */
    private void maybeRunScheduled(ExtDataStore.ExtConfigData config,
                                   ExtPullService.PullConfig pull, ZonedDateTime now) {
        LocalTime target = LocalTime.parse(pull.scheduleTime());
        ZonedDateTime todayTarget = now.with(target);
        if (now.isBefore(todayTarget) || !isScheduledDay(now, pull)) {
            return;
        }
        if (ranAtOrAfter(pull, todayTarget)) {
            return;   // 重启不重拉当天
        }
        dispatch(config);
    }

    /** 单飞派发（虚拟线程；异常记 last_status=error，不拖垮轮询）。 */
    private void dispatch(ExtDataStore.ExtConfigData config) {
        if (running.putIfAbsent(config.id(), true) != null) {
            return;
        }
        Thread.ofVirtual().name("ext-pull-" + config.id(), 0).start(() -> {
            try {
                Map<String, Object> result = pullService.runPull(config, null);
                log.info("ext pull scheduled {}: {} rows", config.id(), result.get("rows"));
            } catch (RuntimeException e) {
                log.warn("ext pull scheduled {} failed: {}", config.id(), e.toString());
            } finally {
                running.remove(config.id());
            }
        });
    }

    /** 时间窗口判定（HH:MM，支持跨午夜；空 = 不限）。 */
    static boolean inTimeWindow(ExtPullService.PullConfig pull, ZonedDateTime now) {
        String start = pull.timeWindowStart();
        String end = pull.timeWindowEnd();
        if (start == null || start.isBlank() || end == null || end.isBlank()) {
            return true;
        }
        String clock = now.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm"));
        if (start.compareTo(end) <= 0) {
            return start.compareTo(clock) <= 0 && clock.compareTo(end) < 0;
        }
        return clock.compareTo(start) >= 0 || clock.compareTo(end) < 0;   // 跨午夜
    }

    /** 今天是否计划日：daily 恒真；weekly=星期几；monthly=日号（短月跳过）；
     *  trading_only 跳过周六日。越界 schedule_day 视为 1（上游同语义）。 */
    static boolean isScheduledDay(ZonedDateTime now, ExtPullService.PullConfig pull) {
        String period = pull.schedulePeriod() == null ? "daily" : pull.schedulePeriod();
        int day = pull.scheduleDay() == null ? 1 : pull.scheduleDay();
        switch (period) {
            case "weekly" -> {
                if (day < 1 || day > 7) {
                    day = 1;
                }
                if (now.getDayOfWeek().getValue() != day) {
                    return false;
                }
            }
            case "monthly" -> {
                if (day < 1 || day > 31) {
                    day = 1;
                }
                if (now.getDayOfMonth() != day) {
                    return false;
                }
            }
            default -> {
                // daily：恒真
            }
        }
        return !(pull.scheduleTradingOnly() && now.getDayOfWeek().getValue() > 5);
    }

    /** last_run（UTC ISO）是否已不早于今日目标——重启防重拉；解析失败按未拉过
     *  （拉取幂等，宁可重拉也不整天静默跳过）。 */
    static boolean ranAtOrAfter(ExtPullService.PullConfig pull, ZonedDateTime target) {
        String raw = pull.lastRun();
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            ZonedDateTime ran = ZonedDateTime.parse(raw);
            return ran.withZoneSameInstant(CN_TZ).isAfter(target.minusSeconds(1));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 当前运行中配置数（观测面）。 */
    public int runningCount() {
        return running.size();
    }
}
