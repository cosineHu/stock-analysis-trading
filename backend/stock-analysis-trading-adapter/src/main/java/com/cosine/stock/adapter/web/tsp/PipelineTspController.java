package com.cosine.stock.adapter.web.tsp;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管道任务端点族空形占位（M4 收口小修）：TSP 前端 Layout 数据同步指示器
 * 周期轮询 {@code GET /api/pipeline/jobs}（active_id 驱动「同步中」徽标），
 * 本仓管道调度器（PipelineScheduler）无用户可见任务注册表面——按「未启用态
 * 空形占位」惯例（spec Further Notes：后端空形，前端零改动无 toast 噪音）
 * 返回空任务态：恒无活动任务、任务列表恒空。
 *
 * <p>{@code /run}/{@code /jobs/{id}}/{@code /jobs/{id}/cancel} 为任务操作面，
 * 返回 501 {detail}（MiningTspController 未启用态同款）；{@code /jobs} 空形
 * 消费 Layout 轮询、{@code /jobs?limit} 的 limit 参数接受但无行为差异。
 */
@RestController
@RequestMapping("/api/pipeline")
public class PipelineTspController {

    private static final String NOT_ENABLED_DETAIL =
            "同步任务面板未启用（本仓管道调度无用户可见任务面），当前恒无活动任务";

    /** 任务列表空形：{active_id: null, jobs: []}（Layout 轮询消费形状；Map.of 拒 null 值）。 */
    @GetMapping("/jobs")
    public Map<String, Object> jobs(@RequestParam(required = false) Integer limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("active_id", null);
        body.put("jobs", List.of());
        return body;
    }

    /** 任务操作面（M4.5 评估后接入）：501 {detail} 未启用态。 */
    @PostMapping("/run")
    public org.springframework.http.ResponseEntity<Map<String, Object>> run() {
        return notEnabled();
    }

    @GetMapping("/jobs/{id}")
    public org.springframework.http.ResponseEntity<Map<String, Object>> job(@PathVariable String id) {
        return notEnabled();
    }

    @PostMapping("/jobs/{id}/cancel")
    public org.springframework.http.ResponseEntity<Map<String, Object>> cancel(@PathVariable String id) {
        return notEnabled();
    }

    private static org.springframework.http.ResponseEntity<Map<String, Object>> notEnabled() {
        return org.springframework.http.ResponseEntity.status(
                org.springframework.http.HttpStatus.NOT_IMPLEMENTED)
                .body(Map.of("detail", NOT_ENABLED_DETAIL, "message", NOT_ENABLED_DETAIL));
    }
}
