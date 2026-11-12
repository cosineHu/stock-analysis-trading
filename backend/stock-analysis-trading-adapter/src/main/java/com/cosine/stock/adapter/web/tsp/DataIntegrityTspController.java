package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.data.executor.IntegrityScanExe;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据完整性巡检（上游 api/data.py /integrity 三端点对偶）。
 *
 * <ul>
 *   <li>GET /api/data/integrity → {report}：上次自检报告（无 → null，前端
 *       显示「未自检」；不伪造空报告）。</li>
 *   <li>POST /api/data/integrity/scan → {job_id}：异步自检任务（PipelineJobStore
 *       单飞行 + 虚拟线程），前端经既有 /api/pipeline/jobs/{id} 轮询进度；
 *       终态后前端自行失效 dataIntegrity 查询拿新报告。</li>
 *   <li>POST /api/data/integrity/repair → 如实拒绝：修复需逐日精准回补
 *       （repair_daily 子系统：按 issue 拉指定 symbol+date 再重算依赖），
 *       本仓管道只有整段回填面。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/data/integrity")
public class DataIntegrityTspController {

    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    static final String JOB_NAME = "integrity-scan";

    private final IntegrityScanExe scanExe;
    private final PipelineJobStore jobStore;
    private final Clock clock;

    public DataIntegrityTspController(IntegrityScanExe scanExe, PipelineJobStore jobStore,
                                      Clock clock) {
        this.scanExe = scanExe;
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
        // forced=true：同一份报告可重复自检（覆盖旧报告），无当日幂等语义
        jobStore.claim(JOB_NAME, today, true);
        Thread.ofVirtual().name("integrity-scan-" + today).start(() -> {
            long started = System.currentTimeMillis();
            try {
                scanExe.scan(lookbackDays, assetTypes);
                jobStore.succeed(JOB_NAME, today, System.currentTimeMillis() - started);
            } catch (RuntimeException e) {
                jobStore.fail(JOB_NAME, today, System.currentTimeMillis() - started,
                        com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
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

    /** POST /repair：逐日精准回补子系统未建 → 如实拒绝（400 + 替代路径）。 */
    @PostMapping("/repair")
    public Map<String, Object> repair(@RequestBody(required = false) Map<String, Object> body) {
        throw new BizException("INTEGRITY-501",
                "逐日精准回补（repair_daily）本部署未建；缺失日期请重跑盘后管道"
                        + "（数据页「获取数据」/POST /api/pipeline/run）整段补齐后重新自检");
    }

    private static int intField(Map<String, Object> body, String field) {
        Object raw = body.get(field);
        if (raw instanceof Number n) {
            return n.intValue();
        }
        throw new BizException("INTEGRITY-002", field + " 必须是整数");
    }
}
