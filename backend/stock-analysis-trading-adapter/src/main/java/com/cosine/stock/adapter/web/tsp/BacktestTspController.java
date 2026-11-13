package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.backtest.BacktestJobRegistry;
import com.cosine.stock.app.backtest.BacktestMarketView;
import com.cosine.stock.app.backtest.BacktestQuotaService;
import com.cosine.stock.app.backtest.BacktestRequests;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.BacktestErrors;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * TSP 兼容 backtest 端点族（票 M4-03，ADR-0006 原生 JSON、无 COLA 包装；
 * 路径/形状/事件语义镜像 TSP app/api/backtest.py，port-trace 同票登记）。
 * 响应形状见 docs/api-contract §2.8：
 * <pre>
 * GET  /api/backtest/status              → {available, quota{...}, panel_cache{...}}
 * POST /api/backtest/run                 体 BacktestRequest → BacktestResult（同步）
 * POST /api/backtest/strategy/run        体 → {ok, run_id, job_key, status[, result]}（异步发起）
 * GET  /api/backtest/strategy/stream     SSE（Query 全参数；progress/done/error 事件）
 * POST /api/backtest/strategy/cancel     体 {qs} → {ok[, message]}（qs 原样回传）
 * GET  /api/backtest/strategy/evidence   Query 全参数 → run_card+五道门（吸收改进项07）
 * GET  /api/backtest/optimize-robust/preview → 501 {detail}（未启用态空形占位；上游更名）
 * GET  /api/backtest/optimize-robust/stream  → 501 {detail}（同上，B 组 #18 端点更名）
 * POST /api/backtest/optimize-robust/cancel  → {ok:false, message}
 * GET  /api/backtest/walkforward/preview  → 501 {detail}（上游新增 preview 端点占位）
 * GET  /api/backtest/walkforward/stream  → 501 {detail}（同上）
 * POST /api/backtest/walkforward/cancel  → {ok:false, message}
 * GET  /api/backtest/strategy/runs/{run_id}/evidence → 404 {detail}（本仓无版本记录面，诚实占位）
 * </pre>
 *
 * <p>SSE 语义（TSP strategy_stream 同构）：相同参数（+user 维度）的任务只启动一次，
 * 多连接订阅同一任务；断开连接不取消任务（仅显式 cancel 生效）；结果保留
 * {@link BacktestJobRegistry#TTL_MILLIS} 供重连拿终态。事件：progress{day,total,date,equity}
 * （引擎 portfolio 检查点约每 20 交易日一报；重连从历史游标回放）、done（完整结果）、
 * error{message}。连接前 4xx 预检：参数非法 400 / 配额触达 429（{detail} 形状），
 * 前端 fetch(Accept: text/event-stream) 探测。
 *
 * <p>未启用态（M4.5 面）：optimize/walkforward 任务创建端点 501 形状、cancel 干净
 * {ok:false}——前端探测后走「未启用」降级，无全局 toast 噪音（spec Further Notes 修正）。
 */
@RestController
@RequestMapping("/api/backtest")
public class BacktestTspController {

    private static final Logger log = LoggerFactory.getLogger(BacktestTspController.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 泵循环空转间隔（TSP 0.5s 轮询同量级）。 */
    private static final long PUMP_POLL_MILLIS = 200;
    /** 静默心跳间隔（防中间层空闲断连；M3 SseEmitterRegistry 心跳惯例）。 */
    private static final long PUMP_HEARTBEAT_MILLIS = 15_000;
    /** 单用户并发 SSE 流上限（§12.1 SSE 治理：单用户并发连接数上限）。 */
    private static final int MAX_STREAMS_PER_USER = 4;

    private static final String NOT_ENABLED_DETAIL =
            "参数优化（optimizer）未启用（M4.5 顺延），当前版本无此功能";
    private static final String WF_NOT_ENABLED_DETAIL =
            "步进优化（walk-forward）未启用（M4.5 顺延），当前版本无此功能";

    private final BacktestJobExe jobExe;
    private final BacktestJobRegistry registry;
    private final BacktestMarketView marketView;
    private final BacktestQuotaService quota;
    private final UserContextResolver users;
    private final com.cosine.stock.app.backtest.BacktestEvidenceExe evidenceExe;
    private final ExecutorService pumpExecutor;
    /** 单用户在开 SSE 流计数（连接关闭/出错/超时均递减）。 */
    private final Map<String, Integer> openStreams = new java.util.concurrent.ConcurrentHashMap<>();

    public BacktestTspController(BacktestJobExe jobExe, BacktestJobRegistry registry,
                                 BacktestMarketView marketView, BacktestQuotaService quota,
                                 UserContextResolver users,
                                 com.cosine.stock.app.backtest.BacktestEvidenceExe evidenceExe) {
        this.jobExe = jobExe;
        this.registry = registry;
        this.marketView = marketView;
        this.quota = quota;
        this.users = users;
        this.evidenceExe = evidenceExe;
        ThreadFactory factory = Thread.ofVirtual().name("backtest-sse-", 0).factory();
        this.pumpExecutor = Executors.newThreadPerTaskExecutor(factory);
    }

    // ── 状态 ──────────────────────────────────────────────────────────

    /** 可用性 + 配额/面板缓存面板（配额触达经 status 可见，spec 验收项）。 */
    @GetMapping("/status")
    public Map<String, Object> status() {
        long userId = quota.currentUserId();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("available", true);
        body.put("quota", quota.snapshot(userId));
        attachPanelCacheTelemetry(body);
        return body;
    }

    // ── 基础回测（POST /run，同步） ─────────────────────────────────── */

    /**
     * 基础回测：entries/exits 策略 id 列表 → 信号掩码直入同一 matrix 引擎
     * （不引 vectorbt；与策略路径同编排同口径——BacktestJobExe 对拍面）。
     */
    @PostMapping("/run")
    public Map<String, Object> run(@RequestBody Map<String, Object> body) {
        List<String> symbols = stringList(body.get("symbols"));
        List<String> entries = stringList(body.get("entries"));
        List<String> exits = stringList(body.get("exits"));
        if (symbols.isEmpty()) {
            throw new BizException(BacktestErrors.PARAM_INVALID, "symbols is required");
        }
        LocalDate start = parseDate(body.get("start"));
        LocalDate end = parseDate(body.get("end"));
        Map<String, Object> payload = jobExe.runBasic(symbols, entries, exits, start, end,
                optDouble(body.get("stop_loss_pct")), optInt(body.get("max_hold_days")),
                optDouble(body.get("fees_pct")), optDouble(body.get("slippage_bps")),
                str(body.get("matching")));
        return stampDailyDataRevisions(payload, null);
    }

    /** 响应戳 daily_data_revisions（TSP _stamp_daily_data；revisions 显式传 job 已捕获戳）。 */
    private Map<String, Object> stampDailyDataRevisions(Map<String, Object> payload,
                                                        Map<String, String> revisions) {
        Map<String, Object> out = new LinkedHashMap<>(payload);
        out.put("daily_data_revisions",
                revisions != null ? revisions : registry.currentRevisions());
        return out;
    }

    // ── 策略回测（异步发起 + SSE + cancel） ─────────────────────────── */

    /** 异步发起（或命中既有同参任务）：run_id/job key 返回；完成后经 stream 拿终态。 */
    @PostMapping("/strategy/run")
    public Map<String, Object> strategyRun(@RequestBody Map<String, Object> body) {
        BacktestRequests.StrategyParams params = BacktestRequests.fromBody(body);
        BacktestJobExe.Launch launch = jobExe.launchStrategy(params, params.force());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("run_id", launch.job().key());
        payload.put("job_key", launch.job().key());
        payload.put("status", launch.job().done()
                ? (launch.job().error() != null ? "error" : "done") : "running");
        if (launch.job().done() && launch.job().error() == null) {
            payload.put("result", launch.job().result());
        }
        if (launch.job().done() && launch.job().error() != null) {
            payload.put("error", launch.job().error());
        }
        return stampDailyDataRevisions(payload, launch.job().revisions());
    }


    /** SSE 流式策略回测（TSP strategy_stream 同构；详见类注）。 */
    @GetMapping("/strategy/stream")
    public SseEmitter strategyStream(@RequestParam Map<String, String> query) {
        String user = users.currentUsername();
        // 连接前 4xx 预检：参数解析/校验失败 → 400 {detail}（先于计数闸——否则每笔
        // 坏参数请求永久漏占一个 SSE 槽位，积攒后把合法请求也挤成 429，CI 实测泄漏路径）；
        // 随后连接数/配额超限 → 429
        BacktestRequests.StrategyParams params = BacktestRequests.fromQuery(query);
        if (openStreams.compute(user, (k, open) -> open == null ? 1 : open + 1)
                > MAX_STREAMS_PER_USER) {
            openStreams.compute(user, (k, open) -> open == null ? 0 : open - 1);
            throw new BizException(BacktestErrors.QUOTA_EXCEEDED,
                    "SSE 连接数超限（每用户 ≤ " + MAX_STREAMS_PER_USER + "）");
        }
        BacktestJobExe.Launch launch;
        try {
            launch = jobExe.launchStrategy(params, params.force());
        } catch (RuntimeException | Error e) {
            openStreams.computeIfPresent(user,
                    (k, open) -> open <= 1 ? null : open - 1);
            throw e;
        }
        BacktestJobRegistry.Job job = launch.job();
        log.info("backtest stream: job={}, created={}, user={}", job.key(), launch.created(), user);

        SseEmitter emitter = new SseEmitter(0L);
        java.util.concurrent.atomic.AtomicBoolean dismissed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Future<?> pump = pumpExecutor.submit(() -> pump(emitter, job));
        Runnable dispose = () -> {
            if (dismissed.compareAndSet(false, true)) {
                openStreams.computeIfPresent(user,
                        (k, open) -> open <= 1 ? null : open - 1);
                pump.cancel(true);
            }
        };
        emitter.onCompletion(dispose);
        emitter.onTimeout(dispose);
        emitter.onError(e -> dispose.run());
        return emitter;
    }

    /**
     * 任务证据卡（吸收改进项 07，VT evidence_harness 五道 hard gates + run card）：
     * Query 全参数与 stream 同链定位任务（不创建不代跑；无任务 404）。证据面
     * fail-closed——任一门失败 validation.passed=false + failed_gate token，
     * HTTP 仍 200（证据本身即产物）。
     */
    @GetMapping("/strategy/evidence")
    public Map<String, Object> strategyEvidence(@RequestParam Map<String, String> query) {
        BacktestRequests.StrategyParams params = BacktestRequests.fromQuery(query);
        Map<String, Object> card = evidenceExe.evidence(params);
        if (card == null) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "无此回测任务（证据面不代跑；先发起回测再取证据）");
        }
        return card;
    }

    /** 取消：体 {qs} 原样回传查询串，后端按参数重算 job key 定位（TSP 同款）。 */
    @PostMapping("/strategy/cancel")
    public Map<String, Object> strategyCancel(@RequestBody Map<String, Object> body) {
        Object qs = body.get("qs");
        BacktestRequests.StrategyParams params = BacktestRequests.fromQs(
                qs instanceof String s ? s : "");
        String key = BacktestJobRegistry.jobKey(users.currentUsername(),
                BacktestRequests.canonicalKeyPayload(params));
        boolean cancelled = registry.cancel(key, users.currentUsername());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", cancelled);
        if (!cancelled) {
            payload.put("message", "任务不存在或已完成");
        }
        return payload;
    }

    // ── 未启用态占位（M4.5：optimize / walk-forward） ───────────────── */

    // 上游更名（B 组 #18）：/optimize/stream → /optimize-robust/{preview,stream}
    @GetMapping("/optimize-robust/preview")
    public org.springframework.http.ResponseEntity<Map<String, Object>> optimizeRobustPreview() {
        return notEnabled(NOT_ENABLED_DETAIL);
    }

    @GetMapping("/optimize-robust/stream")
    public org.springframework.http.ResponseEntity<Map<String, Object>> optimizeRobustStream() {
        return notEnabled(NOT_ENABLED_DETAIL);
    }

    @PostMapping("/optimize-robust/cancel")
    public Map<String, Object> optimizeRobustCancel() {
        return notEnabledCancel();
    }

    /** 上游新增 preview 端点（B 组 #18 占位；未启用态同款 501 空形）。 */
    @GetMapping("/walkforward/preview")
    public org.springframework.http.ResponseEntity<Map<String, Object>> walkforwardPreview() {
        return notEnabled(WF_NOT_ENABLED_DETAIL);
    }

    @GetMapping("/walkforward/stream")
    public org.springframework.http.ResponseEntity<Map<String, Object>> walkforwardStream() {
        return notEnabled(WF_NOT_ENABLED_DETAIL);
    }

    @PostMapping("/walkforward/cancel")
    public Map<String, Object> walkforwardCancel() {
        return notEnabledCancel();
    }

    /**
     * 按 run_id 取回测版本记录（上游 /strategy/runs/{run_id}/evidence 路径 parity）。
     * 本仓证据面为 /strategy/evidence（按参数定位任务，吸收改进项 07）；无版本
     * 记录存储面 → 诚实 404（上游无记录时同 detail 文案）。
     */
    @GetMapping("/strategy/runs/{runId}/evidence")
    public Map<String, Object> strategyRunEvidence(@org.springframework.web.bind.annotation.PathVariable
                                                   String runId) {
        throw new BizException(BacktestErrors.RUN_NOT_FOUND,
                "该回测没有版本记录，旧结果可重新回测生成（run_id=" + runId + "）");
    }

    // （票 M4-07：/candidates CRUD 迁出至 CandidateTspController 真实现，占位空形移除）

    // ── SSE 泵（progress 回放 → 终态 done/error） ───────────────────── */

    private void pump(SseEmitter emitter, BacktestJobRegistry.Job job) {
        int cursor = 0;
        long lastSend = System.currentTimeMillis();
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().comment("connected").reconnectTime(3000));
            }
            while (true) {
                List<BacktestJobRegistry.Progress> history = job.progressSnapshot();
                while (cursor < history.size()) {
                    BacktestJobRegistry.Progress point = history.get(cursor++);
                    send(emitter, "progress", JSON.writeValueAsString(Map.of(
                            "day", point.day(), "total", point.total(),
                            "date", point.date(), "equity", point.equity())));
                    lastSend = System.currentTimeMillis();
                }
                if (job.done()) {
                    if (job.error() != null) {
                        send(emitter, "error", JSON.writeValueAsString(
                                Map.of("message", job.error())));
                    } else {
                        Map<String, Object> stamped = new LinkedHashMap<>(
                                (Map<String, Object>) job.result());
                        stamped.put("daily_data_revisions", job.revisions());
                        send(emitter, "done", JSON.writeValueAsString(stamped));
                    }
                    emitter.complete();
                    return;
                }
                if (System.currentTimeMillis() - lastSend > PUMP_HEARTBEAT_MILLIS) {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().comment("heartbeat"));
                    }
                    lastSend = System.currentTimeMillis();
                }
                TimeUnit.MILLISECONDS.sleep(PUMP_POLL_MILLIS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 连接方断开：pump 取消，任务继续跑
        } catch (IOException | IllegalStateException e) {
            emitter.completeWithError(e);           // 客户端断开：注销 emitter（任务不受影响）
        } catch (Exception e) {
            log.error("backtest SSE pump failed: job={}", job.key(), e);
            emitter.completeWithError(e);
        }
    }

    private static void send(SseEmitter emitter, String event, String json)
            throws IOException {
        synchronized (emitter) {
            emitter.send(SseEmitter.event().name(event).data(json, MediaType.APPLICATION_JSON));
        }
    }

    // ── 小工具 ────────────────────────────────────────────────────────

    private static org.springframework.http.ResponseEntity<Map<String, Object>> notEnabled(
            String detail) {
        // 501 形状（任务创建端点未启用）：{detail} 与 TSP HTTPException 形状一致，
        // 前端预检 fetch 探测后走「未启用」降级
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", detail);
        body.put("message", detail);
        return org.springframework.http.ResponseEntity.status(
                org.springframework.http.HttpStatus.NOT_IMPLEMENTED).body(body);
    }

    private static Map<String, Object> notEnabledCancel() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", false);
        body.put("message", "任务不存在或已完成");
        return body;
    }

    private void attachPanelCacheTelemetry(Map<String, Object> body) {
        var stats = marketView.cacheStats();
        body.put("panel_cache", Map.of(
                "compute_count", stats.computeCount(),
                "hit_count", stats.hitCount(),
                "reuse_count", stats.reuseCount(),
                "compute_millis", stats.computeMillis(),
                "job_count", registry.totalJobs()));
    }

    private static List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            return list.stream().map(String::valueOf).map(String::trim)
                    .filter(s -> !s.isEmpty()).toList();
        }
        return List.of();
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Double optDouble(Object value) {
        return value instanceof Number n ? n.doubleValue() : null;
    }

    private static Integer optInt(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    private static LocalDate parseDate(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(String.valueOf(value));
        } catch (Exception e) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "date must be ISO (yyyy-MM-dd): " + value);
        }
    }

    @PreDestroy
    public void shutdown() {
        pumpExecutor.shutdownNow();
    }
}
