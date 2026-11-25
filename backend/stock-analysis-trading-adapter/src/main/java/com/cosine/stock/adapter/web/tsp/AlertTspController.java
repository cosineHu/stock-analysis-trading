package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.monitor.AlertExe;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TSP 兼容 alerts 端点族（票 M3-04，ADR-0006 原生 JSON、无 COLA 包装；
 * 独立控制器镜像 TSP alerts.py 独立 router 的挂靠面，与 monitor-rules 分域）。
 * 响应形状见 docs/api-contract §2.7：
 * <pre>
 * GET    /api/alerts        Query: days/limit/source/type/ext_columns → {alerts: AlertEvent[], total}
 * DELETE /api/alerts        → {ok, cleared}（清本人全部）
 * DELETE /api/alerts/{ts}   → {ok}（按 ts 删本人单条；未命中 404 ALERT-001）
 * POST   /api/alerts/seed   Query: count/recent → {ok, generated}（演示告警，落库+SSE 不外推）
 * </pre>
 *
 * <p>ext_columns（M143）：逗号分隔 {@code configId.fieldName} → 每条告警附
 * {@code configId__fieldName} 键（上游 api/alerts.py 同形，display 轨取最新分区）；
 * 坏 spec/未知字段静默跳过（展示面不阻断主路径）。days/limit 越界护栏收敛不报错。
 * 鉴权走统一 Spring Security 会话链（未登录 401）；数据按当前登录用户隔离
 * （含按 ts 删的谓词）。
 */
@RestController
@RequestMapping("/api/alerts")
public class AlertTspController {

    private final AlertExe alertExe;

    public AlertTspController(AlertExe alertExe) {
        this.alertExe = alertExe;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) Integer days,
                                    @RequestParam(required = false) Integer limit,
                                    @RequestParam(required = false) String source,
                                    @RequestParam(required = false) String type,
                                    @RequestParam(name = "ext_columns", required = false) String extColumns) {
        return alertExe.list(days, limit, source, type, extColumns);
    }

    @DeleteMapping
    public Map<String, Object> clear() {
        return alertExe.clear();
    }

    @DeleteMapping("/{ts}")
    public Map<String, Object> deleteOne(@PathVariable long ts) {
        alertExe.deleteOne(ts);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        return body;
    }

    @PostMapping("/seed")
    public Map<String, Object> seed(@RequestParam(required = false) Integer count,
                                    @RequestParam(required = false) Boolean recent) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("generated", alertExe.seed(count, recent));
        return body;
    }
}
