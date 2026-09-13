package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.decision.DecisionSignalExe;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 决策信号闭环端点族（候选票 03；TSP 风格原生 JSON、登录用户可读——系统级产物
 * 同 reports V24 语义，非 per-user）。
 * <pre>
 * GET  /api/decision-signals?limit=50  → {signals:[…], stats:{actions:[…], prior_*}}
 * POST /api/decision-signals/evaluate  → {evaluated:n}（盘后管道自动触发外的手动补跑）
 * </pre>
 * 抽取无独立端点——由 M5 报告编排链落库后自动抽取（ReportScheduler 挂点）。
 */
@RestController
@RequestMapping("/api/decision-signals")
public class DecisionSignalTspController {

    private final DecisionSignalExe signals;

    public DecisionSignalTspController(DecisionSignalExe signals) {
        this.signals = signals;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "50") int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("signals", signals.listRecent(limit));
        body.put("stats", signals.stats());
        return body;
    }

    @PostMapping("/evaluate")
    public Map<String, Object> evaluate() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("evaluated", signals.evaluatePending());
        return body;
    }
}
