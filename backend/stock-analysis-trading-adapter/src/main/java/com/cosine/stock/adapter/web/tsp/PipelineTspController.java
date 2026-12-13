package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.adjustment.executor.AdjustmentSyncExe;
import com.cosine.stock.app.pipeline.PipelineJobRunner;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管道任务端点族（parity 清扫收口：原 501 空形桩 → 真 pipeline_jobs 任务面）。
 *
 * <p>对照上游：看板「获取数据」POST /run（异步任务，返回 {job_id, reused}）→
 * 前端 1s 轮询 GET /jobs/{id}（PipelineJob 形状）→ succeeded 后重拉看板；
 * Layout 数据同步指示器轮询 GET /jobs（active_id 驱动「同步中」徽标）。
 * 后端执行体 = PipelineJobRunner（claim 幂等 + pipeline_jobs 落库 + 系统管理员
 * 桥接），虚拟线程异步执行；进度粒度 = 任务级（RUNNING 中 progress 50、终态 100，
 * 无分阶段日志——log 恒空数组诚实）。
 */
@RestController
@RequestMapping("/api/pipeline")
public class PipelineTspController {

    /** 看板「获取数据」对应的管道（盘后：日K 回填→复权→enriched→市场指标）。 */
    static final String DASHBOARD_JOB = "post-market";
    /** 复权因子全市场同步任务（AdjFactorSyncConfig 触发）。 */
    static final String ADJ_FACTOR_JOB = "adj-factor-sync";

    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    private final PipelineJobRunner runner;
    private final PipelineJobStore jobStore;
    private final Clock clock;
    private final AdjustmentSyncExe adjustmentSync;
    private final ParquetInstrumentsRepository instruments;
    private final RealtimeProperties realtimeProperties;
    private final UserContextResolver userContextResolver;

    public PipelineTspController(PipelineJobRunner runner, PipelineJobStore jobStore, Clock clock,
                                 AdjustmentSyncExe adjustmentSync,
                                 ParquetInstrumentsRepository instruments,
                                 RealtimeProperties realtimeProperties,
                                 UserContextResolver userContextResolver) {
        this.runner = runner;
        this.jobStore = jobStore;
        this.clock = clock;
        this.adjustmentSync = adjustmentSync;
        this.instruments = instruments;
        this.realtimeProperties = realtimeProperties;
        this.userContextResolver = userContextResolver;
    }

    /** POST /run：异步启动盘后管道；当日已 RUNNING/SUCCEEDED → reused=true 幂等。 */
    @PostMapping("/run")
    public Map<String, Object> run() {
        LocalDate today = LocalDate.now(clock.withZone(CN));
        Optional<PipelineJobStore.PipelineJob> existing = jobStore.find(DASHBOARD_JOB, today);
        if (existing.isPresent()
                && PipelineJobStore.STATUS_RUNNING.equals(existing.get().status())) {
            return Map.of("job_id", String.valueOf(existing.get().id()), "reused", true);
        }
        if (existing.isPresent()
                && PipelineJobStore.STATUS_SUCCEEDED.equals(existing.get().status())) {
            return Map.of("job_id", String.valueOf(existing.get().id()), "reused", true);
        }
        // 请求线程内先捕获调用者 id（虚拟线程无 SecurityContext）——权重/设置链
        // 按调用者解析；游客（null）回落调度借用面
        Long runAsUser = userContextResolver.currentUserIdOrNull();
        Thread.ofVirtual().name("pipeline-manual-" + today).start(() -> runner.run(DASHBOARD_JOB, true, runAsUser));
        // claim 在异步线程内完成：短暂等待拿到落库行 id（拿不到退化为 job 名寻址）
        String jobId = existing.map(j -> String.valueOf(j.id())).orElse(null);
        for (int i = 0; i < 25 && jobId == null; i++) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            jobId = jobStore.find(DASHBOARD_JOB, today)
                    .map(j -> String.valueOf(j.id())).orElse(null);
        }
        return Map.of("job_id", jobId != null ? jobId : DASHBOARD_JOB, "reused", false);
    }

    /** GET /jobs：{active_id, jobs[]}（Layout 轮询 + 看板恢复进行中任务）。 */
    @GetMapping("/jobs")
    public Map<String, Object> jobs(@RequestParam(required = false) Integer limit) {
        List<PipelineJobStore.PipelineJob> recent = jobStore.recent(limit == null ? 20 : limit);
        String activeId = null;
        List<Map<String, Object>> jobs = new ArrayList<>();
        for (PipelineJobStore.PipelineJob j : recent) {
            if (activeId == null && PipelineJobStore.STATUS_RUNNING.equals(j.status())) {
                activeId = String.valueOf(j.id());
            }
            jobs.add(summary(j));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("active_id", activeId);
        body.put("jobs", jobs);
        return body;
    }

    /** GET /jobs/{id}：数字=行 id；任务名=当日行。PipelineJob 形状（前端 1s 轮询消费）。 */
    @GetMapping("/jobs/{id}")
    public Map<String, Object> job(@PathVariable String id) {
        PipelineJobStore.PipelineJob j = resolve(id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", String.valueOf(j.id()));
        body.put("status", j.status().toLowerCase());
        body.put("stage", j.jobName());
        boolean terminal = PipelineJobStore.STATUS_SUCCEEDED.equals(j.status())
                || PipelineJobStore.STATUS_FAILED.equals(j.status());
        body.put("progress", terminal ? 100 : 50);
        body.put("stage_pct", terminal ? 100 : 50);
        body.put("log", List.of());
        body.put("started_at", j.startedAt());
        body.put("finished_at", j.finishedAt());
        body.put("duration_s", j.durationMs() == null ? null : j.durationMs() / 1000);
        body.put("result", null);
        body.put("error", j.errorSummary());
        return body;
    }

    /** POST /jobs/{id}/cancel：协作式取消未实现（任务将在完成/失败后自行终态）——语义 400。 */
    @PostMapping("/jobs/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id) {
        PipelineJobStore.PipelineJob j = resolve(id);
        if (!PipelineJobStore.STATUS_RUNNING.equals(j.status())) {
            return Map.of("cancelled", j.jobName());
        }
        throw new BizException("PIPE-CANCEL-001", "同步任务不支持中途取消（将在完成或失败后自行结束）");
    }

    /**
     * POST /api/pipeline/adj-factor/run：全市场复权因子同步（上游
     * {@code daily_pipeline.run_adj_factor_sync} 对偶）。委托
     * {@link AdjustmentSyncExe#syncForPipeline}（盘后管道同一条 adjustment-sync
     * 步骤）；job 单飞行——已有 RUNNING 行直接回原 id + reused=true（上游
     * 单飞语义同形）。响应 {job_id, reused}，进度走 GET /jobs/{id} 轮询。
     */
    @PostMapping("/adj-factor/run")
    public Map<String, Object> runAdjFactor() {
        LocalDate today = LocalDate.now(clock.withZone(CN));
        Optional<PipelineJobStore.PipelineJob> existing = jobStore.find(ADJ_FACTOR_JOB, today);
        if (existing.isPresent()
                && PipelineJobStore.STATUS_RUNNING.equals(existing.get().status())) {
            return Map.of("job_id", String.valueOf(existing.get().id()), "reused", true);
        }
        List<String> symbols = universe();
        if (!jobStore.claim(ADJ_FACTOR_JOB, today, true)) {
            return Map.of("job_id", jobStore.find(ADJ_FACTOR_JOB, today)
                    .map(j -> String.valueOf(j.id())).orElse(ADJ_FACTOR_JOB), "reused", true);
        }
        Thread.ofVirtual().name("adj-factor-manual-" + today).start(() -> {
            try (PipelineJobStore.LeaseHeartbeat ignored = jobStore.startHeartbeat(
                    ADJ_FACTOR_JOB, today, PipelineJobStore.DEFAULT_HEARTBEAT_INTERVAL)) {
                long started = System.currentTimeMillis();
                try {
                    adjustmentSync.syncForPipeline(symbols);
                    jobStore.succeed(ADJ_FACTOR_JOB, today, System.currentTimeMillis() - started);
                } catch (RuntimeException e) {
                    jobStore.fail(ADJ_FACTOR_JOB, today, System.currentTimeMillis() - started,
                            SafeEcho.sanitize(e.toString()));
                }
            }
        });
        String jobId = null;
        for (int i = 0; i < 25 && jobId == null; i++) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            jobId = jobStore.find(ADJ_FACTOR_JOB, today)
                    .map(j -> String.valueOf(j.id())).orElse(null);
        }
        return Map.of("job_id", jobId != null ? jobId : ADJ_FACTOR_JOB, "reused", false);
    }

    /**
     * 全市场标的宇宙（盘后管道 universe 同口径）：instruments 全表，目录面缺失时
     * 回退轮询集合（「没数据也能跑」）。
     */
    private List<String> universe() {
        var all = instruments.all();
        if (!all.isEmpty()) {
            List<String> symbols = new ArrayList<>(all.keySet());
            Collections.sort(symbols);
            return symbols;
        }
        return realtimeProperties.getPoll().getSymbols();
    }

    private PipelineJobStore.PipelineJob resolve(String id) {
        if (id == null || id.isBlank()) {
            throw new BizException("PIPE-ID-001", "job id is required");
        }
        if (id.chars().allMatch(Character::isDigit)) {
            return jobStore.recent(50).stream()
                    .filter(j -> String.valueOf(j.id()).equals(id))
                    .findFirst()
                    .orElseThrow(() -> new BizException("PIPE-ID-002", "任务不存在: " + id));
        }
        // 任务名寻址（/run 降级形态）：取该任务当日/最近一行
        return jobStore.recent(50).stream()
                .filter(j -> id.equals(j.jobName()))
                .findFirst()
                .orElseThrow(() -> new BizException("PIPE-ID-002", "任务不存在: " + id));
    }

    private Map<String, Object> summary(PipelineJobStore.PipelineJob j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(j.id()));
        m.put("job_name", j.jobName());
        m.put("trade_date", j.tradeDate() == null ? null : j.tradeDate().toString());
        m.put("status", j.status().toLowerCase());
        m.put("started_at", j.startedAt());
        m.put("finished_at", j.finishedAt());
        m.put("duration_s", j.durationMs() == null ? null : j.durationMs() / 1000);
        m.put("error", j.errorSummary());
        return m;
    }
}
