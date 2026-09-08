package com.cosine.stock.adapter.web.tsp;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * mining 未启用态占位（票 M4-07；挖掘全家族归 M4.5 顺延——spec Out of Scope/
 * ADR-0007 sidecar 双轨裁定，M4 交付「未启用」前端态，前端零改动无全局报错）。
 *
 * <p>形状（前端探测面 miningTask.ts/api.ts）：
 * <ul>
 *   <li>GET /api/backtest/mining/runs → {items: []}（空列表——任务面板空态）；</li>
 *   <li>GET /api/backtest/mining/config → 默认配置（schedule disabled）；</li>
 *   <li>GET /api/backtest/mining/availability → MiningAvailability 全键空形
 *       （eligible=false + 全零值——前端类型键渲染不报错）；</li>
 *   <li>POST runs/auto/cancel + promote/publish + runs/{id} 族 → 501 {detail}
 *       （任务创建端点未启用，前端预检探测后走降级，与 optimize/walkforward 同式）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/backtest/mining")
public class MiningTspController {

    private static final String NOT_ENABLED_DETAIL =
            "因子挖掘（mining）未启用（M4.5 顺延），当前版本无此功能";

    /** 任务列表空形（前端任务面板空态）。 */
    @GetMapping("/runs")
    public Map<String, Object> runs() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", List.of());
        return body;
    }

    /**
     * 调度配置默认形（schedule 关闭——前端配置面板显示未启用；weekday 合法域
     * 0..4，TSP api/mining.py ge=0 le=4，缺省 4）。
     */
    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mining_schedule_enabled", false);
        body.put("mining_schedule_weekday", 4);
        body.put("mining_budget_profile", "balanced");
        return body;
    }

    /**
     * 可用性空形（TSP 前端 MiningAvailability 类型键——eligible=false 全零值
     * 「不可用」语义，无 available/detail 键；前端按类型键渲染不报错）。
     */
    @GetMapping("/availability")
    public Map<String, Object> availability() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("asset_type", "stock");
        body.put("budget_profile", "balanced");
        body.put("trading_bars", 0);
        body.put("required_bars", 0);
        body.put("outer_folds", 0);
        body.put("required_outer_folds", 0);
        body.put("eligible", false);
        body.put("available_start", null);
        body.put("available_end", null);
        body.put("effective_start", null);
        body.put("effective_end", null);
        body.put("suggested_start", null);
        return body;
    }

    @PostMapping("/runs")
    public ResponseEntity<Map<String, Object>> createRun() {
        return notEnabled();
    }

    @GetMapping("/runs/{runId}")
    public ResponseEntity<Map<String, Object>> run(@PathVariable String runId) {
        return notEnabled();
    }

    @GetMapping("/runs/{runId}/result")
    public ResponseEntity<Map<String, Object>> result(@PathVariable String runId) {
        return notEnabled();
    }

    @PostMapping("/runs/{runId}/cancel")
    public ResponseEntity<Map<String, Object>> cancel(@PathVariable String runId) {
        return notEnabled();
    }

    @PostMapping("/auto")
    public ResponseEntity<Map<String, Object>> auto() {
        return notEnabled();
    }

    @PostMapping("/runs/{runId}/candidates/{signature}/promote")
    public ResponseEntity<Map<String, Object>> promote(@PathVariable String runId,
                                                       @PathVariable String signature) {
        return notEnabled();
    }

    @PostMapping("/runs/{runId}/candidates/{signature}/publish")
    public ResponseEntity<Map<String, Object>> publish(@PathVariable String runId,
                                                       @PathVariable String signature) {
        return notEnabled();
    }

    @PatchMapping("/config")
    public ResponseEntity<Map<String, Object>> patchConfig() {
        return notEnabled();
    }

    @DeleteMapping("/runs/{runId}")
    public ResponseEntity<Map<String, Object>> deleteRun(@PathVariable String runId) {
        return notEnabled();
    }

    private static ResponseEntity<Map<String, Object>> notEnabled() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", NOT_ENABLED_DETAIL);
        body.put("message", NOT_ENABLED_DETAIL);
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED).body(body);
    }
}
