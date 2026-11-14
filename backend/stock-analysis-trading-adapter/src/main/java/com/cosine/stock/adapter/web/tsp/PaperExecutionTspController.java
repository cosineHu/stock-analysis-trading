package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.paper.PaperExecutionScheduler;
import com.cosine.stock.app.paper.PaperExecutionServiceExe;
import com.cosine.stock.app.paper.PaperExecutionStore;
import com.cosine.stock.app.user.executor.UserContextResolver;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 模拟盘执行通道（paper-execution）5 路由真做（票05；.scratch/paper-exec/
 * spec——替代 2026-11-12 的 400 PAPER-EXEC-501 具名拒绝面）：冻结策略快照
 * → 绑定独立 paper 账户 → 15s tick 用当日已确认日线信号驱动下单 + 盘中
 * 保护性风控。全部下单走 paper 核心域（同一锁/校验/账本，无第二账本）。
 *
 * <p>错误面（上游 routes.py:117-127 同语义）：域冲突 → 409 PAPER-EXEC-409
 * （中文文案，不含路径/堆栈）；执行器未运行 → 503 PAPER-EXEC-503
 * （ResponseEntity 直回，上游 lifespan 503 同语义）。
 */
@RestController
@RequestMapping("/api/custom/paper-execution")
public class PaperExecutionTspController {

    private final UserContextResolver users;
    private final PaperExecutionServiceExe service;
    private final PaperExecutionScheduler scheduler;

    public PaperExecutionTspController(UserContextResolver users,
                                       PaperExecutionServiceExe service,
                                       PaperExecutionScheduler scheduler) {
        this.users = users;
        this.service = service;
        this.scheduler = scheduler;
    }

    @GetMapping("/bindings")
    public Map<String, Object> bindings() {
        requireWorker();
        return Map.of("bindings", service.list(users.currentUserId()));
    }

    @GetMapping("/state")
    public Map<String, Object> state(@RequestParam(defaultValue = "default") String account) {
        requireWorker();
        long userId = users.currentUserId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("binding", service.findBinding(userId, account).orElse(null));
        return out;
    }

    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody(required = false) Map<String, Object> body,
                                       @RequestParam(defaultValue = "default") String account) {
        requireWorker();
        return service.preview(users.currentUserId(), account, orEmpty(body));
    }

    @PutMapping("/binding")
    public Map<String, Object> bind(@RequestBody(required = false) Map<String, Object> body,
                                    @RequestParam(defaultValue = "default") String account) {
        requireWorker();
        Map<String, Object> payload = orEmpty(body);
        Object revision = payload.get("revision");
        if (!(revision instanceof String r) || r.length() != 64) {
            throw PaperExecutionStore.domainError("revision 须为 64 位十六进制摘要");
        }
        if (!(payload.get("source") instanceof Map)) {
            throw PaperExecutionStore.domainError("请选择策略或有效的策略回测配置");
        }
        boolean disableLegacy = Boolean.TRUE.equals(payload.get("disable_legacy"));
        return Map.of("binding", service.bind(users.currentUserId(), account,
                cast(payload.get("source")), r, disableLegacy));
    }

    @PostMapping("/enabled")
    public Map<String, Object> enabled(@RequestBody(required = false) Map<String, Object> body,
                                       @RequestParam(defaultValue = "default") String account) {
        requireWorker();
        Map<String, Object> payload = orEmpty(body);
        boolean enabled = Boolean.TRUE.equals(payload.get("enabled"));
        return Map.of("binding", service.setEnabled(users.currentUserId(), account, enabled));
    }

    // ── 内部 ──

    /** 执行器未运行 → 503（上游 require_service :112-115 同语义）。 */
    private void requireWorker() {
        if (!scheduler.isRunning()) {
            throw new WorkerUnavailableException("策略跟单扩展未就绪或已有其他执行进程，请检查后端日志");
        }
    }

    /** 503 专用（不走 BizException 面——ErrorHttpStatus 缺省 400 不适用）。 */
    static final class WorkerUnavailableException extends RuntimeException {
        WorkerUnavailableException(String message) {
            super(message);
        }
    }

    @ExceptionHandler(WorkerUnavailableException.class)
    public ResponseEntity<Map<String, Object>> workerUnavailable(WorkerUnavailableException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("errCode", "PAPER-EXEC-503");
        body.put("errMessage", e.getMessage());
        return ResponseEntity.status(503).body(body);
    }

    private static Map<String, Object> orEmpty(Map<String, Object> body) {
        return body == null ? Map.of() : body;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }
}
