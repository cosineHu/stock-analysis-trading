package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.monitor.LadderDevExe;
import com.cosine.stock.app.monitor.MonitorOptionsExe;
import com.cosine.stock.app.monitor.MonitorRuleExe;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TSP 兼容 monitor-rules 端点族（票 M3-03，ADR-0006 原生 JSON、无 COLA 包装；
 * 语义逐条镜像 TSP app/api/monitor_rules.py，port-trace 同票登记）。
 * 路径/形状保持 TSP 蛇形；响应形状见 docs/api-contract §2.7：
 * <pre>
 * GET    /api/monitor-rules           → {rules: MonitorRule[]}（仅本人，created_at 倒序）
 * GET    /api/monitor-rules/options   → MonitorRuleOptions（vendored api.ts L961-978 形状）
 * POST   /api/monitor-rules           体 MonitorRule → {ok, rule}（upsert；校验失败 400）
 * DELETE /api/monitor-rules/{id}      → {ok:true}（未知/他人 id 400 MONITOR-010）
 * POST   /api/monitor-rules/seed      → {ok, generated}（幂等演示规则，固定 demo_monitor_* id）
 * </pre>
 *
 * <p>票 M3-04 追加 dev 端点（求值面归 app/monitor LadderDevExe，与 alerts/
 * SSE/外推发布链同票收口；鉴权不豁免）：
 * <pre>
 * POST   /api/monitor-rules/test-ladder     体 MonitorRule(ladder) → {ok, as_of, sealed_count,
 *                                                   triggered[], not_triggered[]}（零落库零推送零 SSE）
 * POST   /api/monitor-rules/trigger-ladder  体 MonitorRule(ladder) → {ok, triggered, events[]}（真实全链）
 * </pre>
 * 注意 TSP 同名端点无请求体（遍历存量规则）；本仓契约为「对请求体中的
 * ladder 规则演练求值/真实触发」（工单明示），完整 normalize+validate
 * 但不持久化。
 *
 * <p>请求体以原始 Map 透传（MonitorRule 全形状经 app 层 normalize/validate 后
 * jsonb 完整保真落库，未知键不静默丢弃）。鉴权走统一 Spring Security 会话链
 * （未登录 401）；数据按当前登录用户隔离。
 */
@RestController
@RequestMapping("/api/monitor-rules")
public class MonitorTspController {

    private final MonitorRuleExe ruleExe;
    private final MonitorOptionsExe optionsExe;
    private final LadderDevExe ladderDevExe;

    public MonitorTspController(MonitorRuleExe ruleExe, MonitorOptionsExe optionsExe,
                                LadderDevExe ladderDevExe) {
        this.ruleExe = ruleExe;
        this.optionsExe = optionsExe;
        this.ladderDevExe = ladderDevExe;
    }

    @GetMapping
    public Map<String, Object> list() {
        return rules(ruleExe.list());
    }

    @GetMapping("/options")
    public Map<String, Object> options() {
        return optionsExe.options();
    }

    @PostMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> rule) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("rule", ruleExe.save(rule));
        return body;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        ruleExe.delete(id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        return body;
    }

    @PostMapping("/seed")
    public Map<String, Object> seed() {
        MonitorRuleExe.SeedResult result = ruleExe.seed();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("generated", result.generated());
        body.put("ids", result.ids());
        body.put("skipped", result.skipped());   // #490 死规则防护：不可用策略 id 清单
        return body;
    }

    /** Dev 演练求值：不落库不推送不 SSE（LadderDevExe 断言面）。 */
    @PostMapping("/test-ladder")
    public Map<String, Object> testLadder(@RequestBody Map<String, Object> rule) {
        return ladderDevExe.testLadder(rule);
    }

    /** Dev 真实触发全链：落库 → SSE strategy_alert → MONITOR_HIT 外推。 */
    @PostMapping("/trigger-ladder")
    public Map<String, Object> triggerLadder(@RequestBody Map<String, Object> rule) {
        return ladderDevExe.triggerLadder(rule);
    }

    private static Map<String, Object> rules(List<Map<String, Object>> entries) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rules", entries);
        return body;
    }
}
