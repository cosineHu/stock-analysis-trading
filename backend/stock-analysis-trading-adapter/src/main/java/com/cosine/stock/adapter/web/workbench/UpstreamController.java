package com.cosine.stock.adapter.web.workbench;

import com.cosine.stock.app.upstream.UpstreamCheckpointQryExe;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 上游同步中心端点（票 M7-01，路线图 M7）：6 上游 checkpoint 可视化数据面。
 * 纯只读查询（spec Q1：web 端不做 fetch/同步动作——那归
 * {@code scripts/upstream-sync} 与每周 upstream-check Action）；降级面
 * （docs 缺失/离线）为 200 + degraded=true，无 4xx 语义（spec Q3）。
 */
@RestController
@RequestMapping("/api/upstream")
public class UpstreamController {

    private final UpstreamCheckpointQryExe checkpoints;

    public UpstreamController(UpstreamCheckpointQryExe checkpoints) {
        this.checkpoints = checkpoints;
    }

    /** checkpoint 聚合面（TTL 缓存内直返）。 */
    @GetMapping("/checkpoints")
    public Map<String, Object> checkpoints() {
        return toPayload(checkpoints.get());
    }

    /** 强失效缓存并重建（登录用户）。 */
    @PostMapping("/refresh")
    public Map<String, Object> refresh() {
        return toPayload(checkpoints.refresh());
    }

    private static Map<String, Object> toPayload(UpstreamCheckpointQryExe.CheckpointsView view) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("generated_at", view.generatedAt());
        resp.put("degraded", view.degraded());
        resp.put("note", view.note());
        resp.put("sources", view.sources());
        resp.put("traces", view.traces());
        return resp;
    }
}
