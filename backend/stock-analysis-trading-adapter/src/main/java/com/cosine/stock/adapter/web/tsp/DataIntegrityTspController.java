package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.data.executor.IntegrityRepairExe;
import com.cosine.stock.app.data.executor.IntegrityScanExe;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 数据完整性巡检（上游 api/data.py /integrity 三端点对偶）。
 *
 * <ul>
 *   <li>GET /api/data/integrity → {report}：上次自检报告（无 → null，前端
 *       显示「未自检」；不伪造空报告）。</li>
 *   <li>POST /api/data/integrity/scan → {job_id}：异步自检任务（PipelineJobStore
 *       单飞行 + 虚拟线程），前端经既有 /api/pipeline/jobs/{id} 轮询进度；
 *       终态后前端自行失效 dataIntegrity 查询拿新报告。</li>
 *   <li>POST /api/data/integrity/repair → {job_id}：按报告逐日精准回补
 *       （missing/corrupt 两类，按 (资产族, 日期) 重取当日日K后复检落新报告）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/data/integrity")
public class DataIntegrityTspController {

    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    static final String JOB_NAME = "integrity-scan";
    static final String REPAIR_JOB = "integrity-repair";

    private final IntegrityScanExe scanExe;
    private final IntegrityRepairExe repairExe;
    private final PipelineJobStore jobStore;
    private final Clock clock;

    public DataIntegrityTspController(IntegrityScanExe scanExe,
                                      IntegrityRepairExe repairExe,
                                      PipelineJobStore jobStore, Clock clock) {
        this.scanExe = scanExe;
        this.repairExe = repairExe;
        this.jobStore = jobStore;
        this.clock = clock;
    }

    @GetMapping
    public Map<String, Object> integrity() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("report", scanExe.latestReport());
        return body;
    }

    /** POST /scan：body {lookback_days, asset_types} → {job_id}（异步执行，轮询取进度）。 */
    @PostMapping("/scan")
    public Map<String, Object> scan(@RequestBody Map<String, Object> body) {
        int lookbackDays = intField(body, "lookback_days");
        @SuppressWarnings("unchecked")
        List<String> assetTypes = (List<String>) body.getOrDefault("asset_types", List.of());
        LocalDate today = LocalDate.now(clock.withZone(CN));
        // forced 仅允许覆盖终态；并发期间已有 RUNNING 时认领失败，不能再起第二个写报告任务。
        if (!jobStore.claim(JOB_NAME, today, true)) {
            throw new BizException("INTEGRITY-409", "已有完整性任务正在运行，请等待完成后重试");
        }
        Thread.ofVirtual().name("integrity-scan-" + today).start(() -> {
            try (PipelineJobStore.LeaseHeartbeat ignored = jobStore.startHeartbeat(
                    JOB_NAME, today, PipelineJobStore.DEFAULT_HEARTBEAT_INTERVAL)) {
                long started = System.currentTimeMillis();
                try {
                    scanExe.scan(lookbackDays, assetTypes);
                    jobStore.succeed(JOB_NAME, today, System.currentTimeMillis() - started);
                } catch (RuntimeException e) {
                    jobStore.fail(JOB_NAME, today, System.currentTimeMillis() - started,
                            SafeEcho.sanitize(e.toString()));
                }
            }
        });
        // 短暂等待拿到落库行 id（与 PipelineTspController#run 同构；拿不到退化为任务名寻址）
        String jobId = null;
        for (int i = 0; i < 25 && jobId == null; i++) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            jobId = jobStore.find(JOB_NAME, today)
                    .map(j -> String.valueOf(j.id())).orElse(null);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("job_id", jobId != null ? jobId : JOB_NAME);
        return out;
    }

    /**
     * POST /repair：按当前自检报告逐日精准回补（撤 INTEGRITY-501）。
     *
     * <p>体 {@code {report_id}}（32 位十六进制，上游 pattern 同宽）。前置校验同步返回：
     * 报告不存在或 id 不符 → <b>409</b>「自检报告已变化」；无可修补项 → 400；
     * 日K能力缺失 → 403。通过后排异步任务（PipelineJobStore），回 {@code {job_id}}，
     * 前端经 /api/pipeline/jobs/{id} 轮询；修完自动复检落新报告
     * （仍有可修补项 → 任务失败并带原因，不谎报成功）。
     */
    @PostMapping("/repair")
    public Map<String, Object> repair(@RequestBody(required = false) Map<String, Object> body) {
        Object raw = body == null ? null : body.get("report_id");
        String reportId = raw == null ? "" : String.valueOf(raw).trim();
        if (!reportId.matches("^[a-f0-9]{32}$")) {
            throw new BizException("INTEGRITY-002", "report_id 必须是 32 位十六进制自检报告 id");
        }
        repairExe.validate(reportId);
        LocalDate today = LocalDate.now(clock.withZone(CN));
        if (!jobStore.claim(REPAIR_JOB, today, true)) {
            throw new BizException("INTEGRITY-409", "已有完整性修复任务正在运行，请等待完成后重试");
        }
        Thread.ofVirtual().name("integrity-repair-" + today).start(() -> {
            try (PipelineJobStore.LeaseHeartbeat ignored = jobStore.startHeartbeat(
                    REPAIR_JOB, today, PipelineJobStore.DEFAULT_HEARTBEAT_INTERVAL)) {
                long started = System.currentTimeMillis();
                try {
                    Map<String, Object> report = repairExe.repair(reportId);
                    Object error = report.get("repair_error");
                    if (error != null) {
                        jobStore.fail(REPAIR_JOB, today, System.currentTimeMillis() - started,
                                SafeEcho.sanitize(String.valueOf(error)));
                    } else {
                        jobStore.succeed(REPAIR_JOB, today, System.currentTimeMillis() - started);
                    }
                } catch (RuntimeException e) {
                    jobStore.fail(REPAIR_JOB, today, System.currentTimeMillis() - started,
                            SafeEcho.sanitize(e.toString()));
                }
            }
        });
        String jobId = awaitJobId(today);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("job_id", jobId != null ? jobId : REPAIR_JOB);
        return out;
    }

    /** 短等待拿到落库行 id（与 /scan 同构；拿不到退化为任务名寻址）。 */
    private String awaitJobId(LocalDate today) {
        String jobId = null;
        for (int i = 0; i < 25 && jobId == null; i++) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            jobId = jobStore.find(REPAIR_JOB, today)
                    .map(j -> String.valueOf(j.id())).orElse(null);
        }
        return jobId;
    }

    private static int intField(Map<String, Object> body, String field) {
        Object raw = body.get(field);
        if (raw instanceof Number n) {
            return n.intValue();
        }
        throw new BizException("INTEGRITY-002", field + " 必须是整数");
    }
}
