package com.cosine.stock.app.track;

import com.cosine.stock.app.pipeline.PipelineCompletionListener;
import com.cosine.stock.app.pipeline.PostMarketPipeline;
import com.cosine.stock.infrastructure.storage.track.TrackRepository;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.TrackRegistrationRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 注册跟踪盘后回调（票 M4-09）：{@link PipelineCompletionListener} 接缝挂入——
 * 盘后管道 SUCCEEDED 落账后即跑（enriched 就绪即跑，非挂钟；M3 监控引擎
 * onPipelineSucceeded 同款接缝，PipelineJobRunner 逐监听者通知、异常隔离）。
 *
 * <p>单轮编排：读全部 ACTIVE 注册（{@code activeForAllUsers}，暂停/注销即不在
 * 扫描面 = 停跑）→ 逐注册 {@link TrackRunExe#runRegistration} → 单注册异常
 * try-catch 隔离（WARN 留痕整轮继续——工单「单注册异常不拖垮整轮回调」）→
 * 保留窗口惰性清理（app.track.retention-days 天前的记账/信号行，alerts 写时
 * 惰性清理同款，不建定时任务）。
 *
 * <p>门禁：仅 post-market 管道触发；管线总开关关闭（app.pipeline.enabled=false，
 * 离线演练 flags）整轮跳过并留计数。幂等不靠冷却靠存储键（(registration_id,
 * trade_date) upsert 覆盖当日点）——同日重跑安全。
 *
 * <p><b>无进程内状态（声明）</b>：本监听器与执行链不持有任何内存态（全量状态在
 * track 三表）——「保留窗口清理有无条件出清路径（内存/表双面）」的内存面不适用，
 * 表面无条件出清 = {@link TrackRepository#purgeAll()}；轮次计数器仅观测用
 * （{@link #status()}），不承载语义。
 */
@Component
public class TrackPipelineListener implements PipelineCompletionListener {

    private static final Logger log = LoggerFactory.getLogger(TrackPipelineListener.class);

    private final TrackRepository repository;
    private final TrackRunExe runExe;
    private final boolean pipelineEnabled;
    private final int retentionDays;
    private final boolean retentionEnabled;

    private final AtomicLong roundCount = new AtomicLong();
    private final AtomicLong skippedRoundCount = new AtomicLong();
    private final AtomicLong failedRegistrationCount = new AtomicLong();
    private volatile String lastRunDate;
    private volatile int lastBooked;
    private volatile int lastFailed;
    private volatile String lastError;

    public TrackPipelineListener(TrackRepository repository, TrackRunExe runExe,
                                 @Value("${app.pipeline.enabled:true}") boolean pipelineEnabled,
                                 @Value("${app.track.retention-days:365}") int retentionDays) {
        this.repository = repository;
        this.runExe = runExe;
        this.pipelineEnabled = pipelineEnabled;
        this.retentionDays = retentionDays;
        this.retentionEnabled = retentionDays > 0;
    }

    @Override
    public void onPipelineSucceeded(String jobName, LocalDate tradeDate) {
        if (!PostMarketPipeline.NAME.equals(jobName)) {
            return;
        }
        if (!pipelineEnabled) {
            skippedRoundCount.incrementAndGet();
            return;   // 离线演练 flags：跟踪禁用（status 可查）
        }
        roundCount.incrementAndGet();
        lastRunDate = String.valueOf(tradeDate);
        List<TrackRegistrationRow> registrations = repository.activeForAllUsers();
        int booked = 0;
        int failed = 0;
        for (TrackRegistrationRow registration : registrations) {
            try {
                booked += runExe.runRegistration(registration, tradeDate);
            } catch (RuntimeException e) {
                // 单注册异常隔离：该注册跳过留痕，整轮继续（快照损坏/数据缺陷不扩散）
                failed++;
                failedRegistrationCount.incrementAndGet();
                lastError = truncate(registration.id() + ": " + e.getMessage());
                log.warn("track registration run failed (round continues): id={} err={}",
                        registration.id(), e.getMessage());
            }
        }
        lastBooked = booked;
        lastFailed = failed;
        if (!retentionEnabled) {
            return;
        }
        try {
            LocalDate cutoff = tradeDate.minusDays(retentionDays);
            int prunedRuns = repository.deleteRunsBefore(cutoff);
            int prunedSignals = repository.deleteSignalsBefore(cutoff);
            if (prunedRuns > 0 || prunedSignals > 0) {
                log.info("track retention pruned {} run(s) / {} signal(s) before {}",
                        prunedRuns, prunedSignals, cutoff);
            }
        } catch (RuntimeException e) {
            // 清理失败不拖垮回调结果（本轮记账已落库）
            lastError = truncate("retention: " + e.getMessage());
            log.warn("track retention cleanup failed (bookings unaffected): {}", e.getMessage());
        }
    }

    /** 监听器状态（观测面：轮次/跳过计数、最近一轮记账与失败数、保留窗口）。 */
    public Map<String, Object> status() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("enabled", pipelineEnabled);
        s.put("round_count", roundCount.get());
        s.put("skipped_round_count", skippedRoundCount.get());
        s.put("failed_registration_count", failedRegistrationCount.get());
        s.put("last_run_date", lastRunDate);
        s.put("last_booked", lastBooked);
        s.put("last_failed", lastFailed);
        s.put("retention_days", retentionEnabled ? retentionDays : 0);
        s.put("last_error", lastError);
        return s;
    }

    private static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= 200 ? text : text.substring(0, 200);
    }
}
