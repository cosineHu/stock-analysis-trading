package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.backtest.BacktestEvidenceExe;
import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.backtest.BacktestJobRegistry;
import com.cosine.stock.app.backtest.BacktestMarketView;
import com.cosine.stock.app.backtest.BacktestQuotaService;
import com.cosine.stock.app.backtest.BacktestRequests;
import com.cosine.stock.app.backtest.BacktestRunsExe;
import com.cosine.stock.app.backtest.StrategyOptimizeExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.BacktestErrors;
import com.cosine.stock.domain.strategy.optimize.ParamGrid;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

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
 * GET  /api/backtest/optimize-robust/preview → {k_segments, windows, warnings}（§四十三-2 翻真）
 * GET  /api/backtest/optimize-robust/stream  → SSE job{key}/progress/done/error（稳健优化全网格）
 * POST /api/backtest/optimize-robust/cancel  → 体 {job_key} → {ok[, message]}
 * GET  /api/backtest/walkforward/preview  → {n_folds, folds, warnings}（同上翻真）
 * GET  /api/backtest/walkforward/stream  → SSE job{key}/progress{fold}/done/error
 * POST /api/backtest/walkforward/cancel  → 体 {job_key} → {ok[, message]}
 * GET  /api/backtest/strategy/runs/{run_id}/evidence → 404 {detail}（本仓无版本记录面，诚实占位）
 * GET  /api/backtest/runs?limit=&status= → {runs:[...]}（M14-P2 运行历史，留痕表 V40）
 * GET  /api/backtest/runs/{run_key} → 详情（request/metrics/data_stale/disclaimer；跨用户 404）
 * </pre>
 *
 * <p>SSE 语义（TSP strategy_stream 同构）：相同参数（+user 维度）的任务只启动一次，
 * 多连接订阅同一任务；断开连接不取消任务（仅显式 cancel 生效）；结果保留
 * {@link BacktestJobRegistry#TTL_MILLIS} 供重连拿终态。事件：progress{day,total,date,equity}
 * （引擎 portfolio 检查点约每 20 交易日一报；重连从历史游标回放）、done（完整结果）、
 * error{message}。连接前 4xx 预检：参数非法 400 / 配额触达 429（{detail} 形状），
 * 前端 fetch(Accept: text/event-stream) 探测。
 *
 * <p>optimize/walkforward 族（§四十三-2，checkpoint）：M4.5 的 501 未启用态翻真
 * ——Java 原生移植（StrategyOptimizeExe 编排 + domain strategy.optimize 数学核），
 * SSE 事件名 job/progress/done/error 与前端 robustTask/walkforwardTask 协议逐键
 * 对齐；断开连接不取消任务（仅显式 cancel）；V1 无任务去重与结果回放（重连 =
 * 新任务，偏差记录）。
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

    private final BacktestJobExe jobExe;
    private final BacktestJobRegistry registry;
    private final BacktestMarketView marketView;
    private final BacktestQuotaService quota;
    private final UserContextResolver users;
    private final BacktestEvidenceExe evidenceExe;
    private final StrategyOptimizeExe optimizeExe;
    private final BacktestRunsExe runsExe;
    private final ExecutorService pumpExecutor;
    /** 单用户在开 SSE 流计数（连接关闭/出错/超时均递减）。 */
    private final Map<String, Integer> openStreams = new ConcurrentHashMap<>();
    /** 优化/验证任务取消旗标（job_key → flag；任务结束移除，迟到 cancel ok:false）。 */
    private final Map<String, AtomicBoolean> optimizeCancels = new ConcurrentHashMap<>();

    public BacktestTspController(BacktestJobExe jobExe, BacktestJobRegistry registry,
                                 BacktestMarketView marketView, BacktestQuotaService quota,
                                 UserContextResolver users,
                                 BacktestEvidenceExe evidenceExe,
                                 StrategyOptimizeExe optimizeExe,
                                 BacktestRunsExe runsExe) {
        this.jobExe = jobExe;
        this.registry = registry;
        this.marketView = marketView;
        this.quota = quota;
        this.users = users;
        this.evidenceExe = evidenceExe;
        this.optimizeExe = optimizeExe;
        this.runsExe = runsExe;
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
                str(body.get("matching")), str(body.get("asset_type")),
                entryFiltersJson(body.get("entry_filters")));
        return stampDailyDataRevisions(payload, null);
    }

    /**
     * entry_filters 请求体归一（M142）：JSON 串原样、嵌套对象序列化回串——与
     * stream Query 的「JSON 字符串」形态归一（job key 摘要同口径）；null → null。
     */
    private String entryFiltersJson(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String s) {
            return s.isBlank() ? null : s;
        }
        try {
            return new ObjectMapper().writeValueAsString(raw);
        } catch (IOException e) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "entry_filters cannot be serialized: " + e.getMessage());
        }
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
    public SseEmitter strategyStream(@RequestParam Map<String, String> query,
                                     @RequestHeader(value = "Last-Event-ID", required = false)
                                     String lastEventId) {
        long cursor = parseLastEventId(lastEventId);
        String user = users.currentUsername();
        // 连接前 4xx 预检：参数解析/校验失败 → 400 {detail}（先于计数闸——否则每笔
        // 坏参数请求永久漏占一个 SSE 槽位，积攒后把合法请求也挤成 429，CI 实测泄漏路径）；
        // 随后连接数/配额超限 → 429
        BacktestRequests.StrategyParams params = BacktestRequests.fromQuery(query);
        if (cursor > 0) {
            String candidateKey = BacktestJobRegistry.jobKey(user,
                    BacktestRequests.canonicalKeyPayload(params));
            BacktestJobRegistry.Job existing = registry.find(candidateKey);
            if (existing == null || (params.force() && existing.done())) {
                throw new BizException(BacktestErrors.PARAM_INVALID,
                        "Last-Event-ID 超出该任务已产生的事件范围");
            }
            long highestExistingId = existing.progressSnapshot().size() + (existing.done() ? 1L : 0L);
            if (cursor > highestExistingId) {
                throw new BizException(BacktestErrors.PARAM_INVALID,
                        "Last-Event-ID 超出该任务已产生的事件范围");
            }
        }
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
        long highestKnownId = job.progressSnapshot().size() + (job.done() ? 1L : 0L);
        if (cursor > highestKnownId) {
            openStreams.computeIfPresent(user,
                    (k, open) -> open <= 1 ? null : open - 1);
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "Last-Event-ID 超出该任务已产生的事件范围");
        }
        log.info("backtest stream: job={}, created={}, user={}", job.key(), launch.created(), user);

        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean dismissed =
                new AtomicBoolean(false);
        Future<?> pump = pumpExecutor.submit(() -> pump(emitter, job, cursor));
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

    // ── 参数优化 / walk-forward（§四十三-2 翻真：上游 optimize-robust/walkforward
    //    全族——preview 同步 + stream SSE + cancel；Java 原生移植非 sidecar，
    //    编排/数学见 StrategyOptimizeExe + domain strategy.optimize 四件套） ── */

    /** K 段验证窗预览（同步）。 */
    @GetMapping("/optimize-robust/preview")
    public Map<String, Object> optimizeRobustPreview(@RequestParam String start,
                                                     @RequestParam String end,
                                                     @RequestParam(required = false) Integer k_segments) {
        return optimizeExe.previewRobust(requireDate(start, "start"),
                requireDate(end, "end"), k_segments);
    }

    /** fold 预览（同步）。 */
    @GetMapping("/walkforward/preview")
    public Map<String, Object> walkforwardPreview(@RequestParam String start,
                                                  @RequestParam String end,
                                                  @RequestParam(required = false) Integer train_days,
                                                  @RequestParam(required = false) Integer test_days,
                                                  @RequestParam(required = false) Integer step_days) {
        return optimizeExe.previewWalkForward(requireDate(start, "start"),
                requireDate(end, "end"), train_days, test_days, step_days);
    }

    /** 稳健优化流（SSE：job{key} / progress / done / error）。断开连接不取消
     * 任务（仅显式 cancel 生效——上游同语义；V1 无结果回放：断开重连即新任务，
     * 偏差记录）。 */
    @GetMapping("/optimize-robust/stream")
    public SseEmitter optimizeRobustStream(@RequestParam Map<String, String> query) {
        String user = users.currentUsername();
        // 连接前 4xx 预检（先于流闸——坏参数不占槽位，CI 实测泄漏路径同因）
        StrategyOptimizeExe.RobustConfig cfg = parseRobustQuery(query);
        AtomicBoolean cancel = beginOptimizeStream(user);
        String jobKey = "ro_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        SseEmitter emitter = new SseEmitter(0L);
        pumpExecutor.submit(() -> {
            sendQuiet(emitter, "job", json(Map.of("key", jobKey)));
            optimizeCancels.put(jobKey, cancel);
            BacktestQuotaService.ReleaseHandle handle = acquireQuotaQuietly();
            try {
                Map<String, Object> result = optimizeExe.runRobust(cfg,
                        p -> sendQuiet(emitter, "progress", json(p)), cancel::get);
                sendQuiet(emitter, "done", json(result));
                emitter.complete();
            } catch (Throwable e) {
                // M130：Error（NoClassDefFoundError 等）会穿透 catch(Exception) 且本处
                // 无 finally complete → 连接与配额句柄双双泄漏、客户端只等到超时。
                sendQuiet(emitter, "error", json(Map.of("message",
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())));
                emitter.complete();
            } finally {
                optimizeCancels.remove(jobKey);
                releaseStream(user, handle);
            }
        });
        return emitter;
    }

    /** 滚动 walk-forward 流（SSE 同上；progress 带 fold）。 */
    @GetMapping("/walkforward/stream")
    public SseEmitter walkforwardStream(@RequestParam Map<String, String> query) {
        String user = users.currentUsername();
        StrategyOptimizeExe.WalkForwardConfig cfg = parseWalkForwardQuery(query);
        AtomicBoolean cancel = beginOptimizeStream(user);
        String jobKey = "wf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        SseEmitter emitter = new SseEmitter(0L);
        pumpExecutor.submit(() -> {
            sendQuiet(emitter, "job", json(Map.of("key", jobKey)));
            optimizeCancels.put(jobKey, cancel);
            BacktestQuotaService.ReleaseHandle handle = acquireQuotaQuietly();
            try {
                Map<String, Object> result = optimizeExe.runWalkForward(cfg,
                        p -> sendQuiet(emitter, "progress", json(p)), cancel::get);
                sendQuiet(emitter, "done", json(result));
                emitter.complete();
            } catch (Throwable e) {
                // M130：Error（NoClassDefFoundError 等）会穿透 catch(Exception) 且本处
                // 无 finally complete → 连接与配额句柄双双泄漏、客户端只等到超时。
                sendQuiet(emitter, "error", json(Map.of("message",
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())));
                emitter.complete();
            } finally {
                optimizeCancels.remove(jobKey);
                releaseStream(user, handle);
            }
        });
        return emitter;
    }

    /** 取消：体 {job_key} → {ok}（未知/已结束 ok:false + message——前端置 denied 同款容错）。 */
    @PostMapping("/optimize-robust/cancel")
    public Map<String, Object> optimizeRobustCancel(@RequestBody Map<String, Object> body) {
        return cancelOptimizeJob(body);
    }

    @PostMapping("/walkforward/cancel")
    public Map<String, Object> walkforwardCancel(@RequestBody Map<String, Object> body) {
        return cancelOptimizeJob(body);
    }

    /** 流闸（单用户 ≤4）+ 流槽释放件（任务 finally 递减——断开不中断任务）。 */
    private AtomicBoolean beginOptimizeStream(String user) {
        if (openStreams.compute(user, (k, open) -> open == null ? 1 : open + 1)
                > MAX_STREAMS_PER_USER) {
            openStreams.compute(user, (k, open) -> open == null ? 0 : open - 1);
            throw new BizException(BacktestErrors.QUOTA_EXCEEDED,
                    "SSE 连接数超限（每用户 ≤ " + MAX_STREAMS_PER_USER + "）");
        }
        return new AtomicBoolean(false);
    }

    private BacktestQuotaService.ReleaseHandle acquireQuotaQuietly() {
        try {
            return quota.acquire(quota.currentUserId());
        } catch (RuntimeException e) {
            // 配额闸失败不拖垮已建立连接——任务照跑（上游 worker 无配额面同形态）；
            // 记录即不静默
            log.warn("optimize stream quota acquire failed (continuing): {}", e.getMessage());
            return null;
        }
    }

    private void releaseStream(String user, BacktestQuotaService.ReleaseHandle handle) {
        if (handle != null) {
            handle.release();
        }
        openStreams.computeIfPresent(user, (k, open) -> open <= 1 ? null : open - 1);
    }

    private Map<String, Object> cancelOptimizeJob(Map<String, Object> body) {
        Object key = body.get("job_key");
        AtomicBoolean flag = key instanceof String s ? optimizeCancels.get(s) : null;
        Map<String, Object> payload = new LinkedHashMap<>();
        boolean ok = flag != null && flag.compareAndSet(false, true);
        payload.put("ok", ok);
        if (!ok) {
            payload.put("message", "任务不存在或已结束");
        }
        return payload;
    }

    /** robust stream query → 配置（fail-closed：缺键/坏 JSON 400 预检）。 */
    private StrategyOptimizeExe.RobustConfig parseRobustQuery(Map<String, String> q) {
        StrategyOptimizeExe.BtArgs bt = new StrategyOptimizeExe.BtArgs(
                q.getOrDefault("matching", "open_t+1"),
                doubleOr(q.get("fees_pct"), 0.0002),
                doubleOr(q.get("slippage_bps"), 5.0),
                (int) doubleOr(q.get("max_positions"), 10),
                doubleOr(q.get("max_exposure_pct"), 1.0),
                doubleOr(q.get("initial_capital"), 1_000_000.0),
                q.getOrDefault("mode", "position"),
                (int) doubleOr(q.get("holding_days"), 5));
        return new StrategyOptimizeExe.RobustConfig(
                requireParam(q.get("strategy_id"), "strategy_id"),
                parseGrid(requireParam(q.get("param_grid"), "param_grid")),
                requireParam(q.get("objective"), "objective"),
                q.get("direction"),
                (int) doubleOr(q.get("k_segments"), 4),
                (int) doubleOr(q.get("min_trades_total"), 30),
                (int) doubleOr(q.get("stage2_top_n"), 20),
                parseSymbols(q.get("symbols")),
                requireDate(q.get("start"), "start"),
                requireDate(q.get("end"), "end"),
                parseJsonObject(q.get("params"), "params"),
                bt,
                q.containsKey("max_workers") ? (int) doubleOr(q.get("max_workers"), 4) : null);
    }

    /** walkforward stream query → 配置。 */
    private StrategyOptimizeExe.WalkForwardConfig parseWalkForwardQuery(Map<String, String> q) {
        StrategyOptimizeExe.BtArgs bt = new StrategyOptimizeExe.BtArgs(
                q.getOrDefault("matching", "open_t+1"),
                doubleOr(q.get("fees_pct"), 0.0002),
                doubleOr(q.get("slippage_bps"), 5.0),
                (int) doubleOr(q.get("max_positions"), 10),
                doubleOr(q.get("max_exposure_pct"), 1.0),
                doubleOr(q.get("initial_capital"), 1_000_000.0),
                q.getOrDefault("mode", "position"),
                (int) doubleOr(q.get("holding_days"), 5));
        return new StrategyOptimizeExe.WalkForwardConfig(
                requireParam(q.get("strategy_id"), "strategy_id"),
                parseGrid(requireParam(q.get("param_grid"), "param_grid")),
                requireParam(q.get("objective"), "objective"),
                q.get("direction"),
                (int) doubleOr(q.get("train_days"), 252),
                (int) doubleOr(q.get("test_days"), 63),
                (int) doubleOr(q.get("step_days"), 63),
                10,
                parseSymbols(q.get("symbols")),
                requireDate(q.get("start"), "start"),
                requireDate(q.get("end"), "end"),
                parseJsonObject(q.get("params"), "params"),
                bt);
    }

    private static String requireParam(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new BizException(BacktestErrors.PARAM_INVALID, name + " is required");
        }
        return value.trim();
    }

    private static LocalDate requireDate(String value, String name) {
        try {
            return LocalDate.parse(requireParam(value, name));
        } catch (BizException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    name + " must be ISO date: " + value);
        }
    }

    private static double doubleOr(String value, double fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            throw new BizException(BacktestErrors.PARAM_INVALID, "must be a number: " + value);
        }
    }

    /** symbols 逗号串 → 列表（前端 join(',') 同源；null = 全市场）。 */
    private static List<String> parseSymbols(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (String s : value.split(",")) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** param_grid JSON → GridSpec（list / {values} / {min,max,step} 三型；坏 JSON 400）。 */
    private Map<String, ParamGrid.GridSpec> parseGrid(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (IOException e) {
            throw new BizException(BacktestErrors.PARAM_INVALID, "param_grid must be valid JSON");
        }
        if (!root.isObject() || root.isEmpty()) {
            throw new BizException(BacktestErrors.PARAM_INVALID, "param_grid must be a non-empty JSON object");
        }
        Map<String, ParamGrid.GridSpec> grid = new LinkedHashMap<>();
        root.fields().forEachRemaining(e -> {
            JsonNode spec = e.getValue();
            if (spec.isArray()) {
                grid.put(e.getKey(), new ParamGrid.GridSpec.Values(nodeValues(spec)));
            } else if (spec.isObject() && spec.has("values")) {
                grid.put(e.getKey(), new ParamGrid.GridSpec.Values(nodeValues(spec.get("values"))));
            } else if (spec.isObject()) {
                grid.put(e.getKey(), new ParamGrid.GridSpec.Range(
                        spec.has("min") && !spec.get("min").isNull() ? spec.get("min").asDouble() : null,
                        spec.has("max") && !spec.get("max").isNull() ? spec.get("max").asDouble() : null,
                        spec.has("step") && !spec.get("step").isNull() ? spec.get("step").asDouble() : null));
            } else {
                throw new BizException(BacktestErrors.PARAM_INVALID,
                        "param_grid." + e.getKey() + " 必须是列表或 {min,max,step} 对象");
            }
        });
        return grid;
    }

    /** JSON 数组 → 原生值列表（数值/布尔/字符串——ParamGrid 逐值校验消费）。 */
    private static List<Object> nodeValues(JsonNode array) {
        List<Object> out = new ArrayList<>();
        for (JsonNode n : array) {
            if (n.isBoolean()) {
                out.add(n.asBoolean());
            } else if (n.isNumber()) {
                if (n.canConvertToLong()) {
                    out.add(n.asLong());
                } else {
                    out.add(n.asDouble());
                }
            } else {
                out.add(n.asText());
            }
        }
        return out;
    }

    /** params JSON → map（base_params 固定位；空/缺省 → 空 map）。 */
    private Map<String, Object> parseJsonObject(String json, String name) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode root = JSON.readTree(json);
            if (!root.isObject()) {
                throw new BizException(BacktestErrors.PARAM_INVALID, name + " must be a JSON object");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            root.fields().forEachRemaining(e -> {
                JsonNode n = e.getValue();
                if (n.isBoolean()) {
                    out.put(e.getKey(), n.asBoolean());
                } else if (n.isNumber()) {
                    out.put(e.getKey(), n.canConvertToLong() ? (Object) n.asLong() : (Object) n.asDouble());
                } else {
                    out.put(e.getKey(), n.asText());
                }
            });
            return out;
        } catch (IOException e) {
            throw new BizException(BacktestErrors.PARAM_INVALID, name + " must be valid JSON");
        }
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException e) {
            return "{}";
        }
    }



    /**
     * 按 run_id 取回测版本记录（上游 /strategy/runs/{run_id}/evidence 路径 parity）。
     * 本仓证据面为 /strategy/evidence（按参数定位任务，吸收改进项 07）；无版本
     * 记录存储面 → 诚实 404（上游无记录时同 detail 文案）。
     */
    @GetMapping("/strategy/runs/{runId}/evidence")
    public Map<String, Object> strategyRunEvidence(@PathVariable
                                                   String runId) {
        throw new BizException(BacktestErrors.RUN_NOT_FOUND,
                "该回测没有版本记录，旧结果可重新回测生成（run_id=" + runId + "）");
    }

    // ── 运行历史（M14-P2：留痕表 V40 读面——内存注册表 TTL 面的持久对偶） ── */

    /**
     * 本人回测运行历史（倒序）：列表行含指标头三键（total_return/max_drawdown/
     * sharpe，FAILED/CANCELLED 行如实 null）；{@code limit} 1..100 缺省 20，
     * {@code status} 可选 SUCCEEDED|FAILED|CANCELLED（非法 400）。
     */
    @GetMapping("/runs")
    public Map<String, Object> runs(@RequestParam(required = false) Integer limit,
                                    @RequestParam(required = false) String status) {
        if (limit != null && (limit < BacktestRunsExe.LIMIT_MIN
                || limit > BacktestRunsExe.LIMIT_MAX)) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "limit 应在 " + BacktestRunsExe.LIMIT_MIN + ".." + BacktestRunsExe.LIMIT_MAX);
        }
        try {
            return Map.of("runs", runsExe.list(quota.currentUserId(),
                    limit == null ? BacktestRunsExe.LIMIT_DEFAULT : limit, status));
        } catch (IllegalArgumentException e) {
            throw new BizException(BacktestErrors.PARAM_INVALID, e.getMessage());
        }
    }

    /**
     * 单条详情（run_key 定位取最新一条）：完整 request/metrics + 世代对账
     * {@code data_stale} + 免责行；跨用户/不存在 → 404（不泄漏存在性）。
     */
    @GetMapping("/runs/{runKey}")
    public Map<String, Object> runDetail(@PathVariable String runKey) {
        Map<String, Object> detail = runsExe.detail(quota.currentUserId(), runKey);
        if (detail == null) {
            throw new BizException(BacktestErrors.RUN_NOT_FOUND,
                    "查无此回测运行记录: " + runKey);
        }
        return detail;
    }

    // （票 M4-07：/candidates CRUD 迁出至 CandidateTspController 真实现，占位空形移除）

    // ── SSE 泵（progress 回放 → 终态 done/error） ───────────────────── */

    /** Last-Event-ID は strategy stream のみ対応。空白や符号、小数、桁あふれは 400。 */
    static long parseLastEventId(String value) {
        if (value == null) {
            return 0L;
        }
        if (!value.matches("[0-9]+")) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "Last-Event-ID 须为非负整数");
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "Last-Event-ID 须为非负整数");
        }
    }

    private void pump(SseEmitter emitter, BacktestJobRegistry.Job job, long cursor) {
        long lastSend = System.currentTimeMillis();
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().comment("connected").reconnectTime(3000));
            }
            while (true) {
                List<BacktestJobRegistry.Progress> history = job.progressSnapshot();
                while (cursor < history.size()) {
                    BacktestJobRegistry.Progress point = history.get((int) cursor);
                    long eventId = cursor + 1;
                    sendWithId(emitter, eventId, "progress", JSON.writeValueAsString(Map.of(
                            "day", point.day(), "total", point.total(),
                            "date", point.date(), "equity", point.equity())));
                    cursor = eventId;
                    lastSend = System.currentTimeMillis();
                }
                if (job.done()) {
                    // done 可能在本轮 historySnapshot 之后发布；完成态下刷新一次，确保
                    // 所有并发追加的 progress 都先发且 terminal id 紧跟真实历史长度。
                    history = job.progressSnapshot();
                    while (cursor < history.size()) {
                        BacktestJobRegistry.Progress point = history.get((int) cursor);
                        long eventId = cursor + 1;
                        sendWithId(emitter, eventId, "progress", JSON.writeValueAsString(Map.of(
                                "day", point.day(), "total", point.total(),
                                "date", point.date(), "equity", point.equity())));
                        cursor = eventId;
                    }
                    long terminalId = history.size() + 1L;
                    if (cursor == terminalId) {
                        // 客户端已确认消费终态；空关闭避免 EOF 重试时重复终态被客户端丢弃。
                        emitter.complete();
                        return;
                    }
                    if (job.error() != null) {
                        sendWithId(emitter, terminalId, "error", JSON.writeValueAsString(
                                Map.of("message", job.error())));
                    } else {
                        Map<String, Object> stamped = new LinkedHashMap<>(
                                (Map<String, Object>) job.result());
                        stamped.put("daily_data_revisions", job.revisions());
                        sendWithId(emitter, terminalId, "done", JSON.writeValueAsString(stamped));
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

    /** optimize/walkforward 段的静默发送：断开（IOException）不影响任务继续跑
     * ——仅显式 cancel 生效（上游同语义）；sendQuiet 在任务线程内消化异常。 */
    private static void sendQuiet(SseEmitter emitter, String event, String json) {
        try {
            send(emitter, event, json);
        } catch (IOException e) {
            log.debug("optimize SSE send failed (client detached): {}", e.toString());
        }
    }

    private static void send(SseEmitter emitter, String event, String json)
            throws IOException {
        synchronized (emitter) {
            emitter.send(SseEmitter.event().name(event).data(json, MediaType.APPLICATION_JSON));
        }
    }

    /** strategy stream wire id（progress 1-based；terminal = progress count + 1）。 */
    private static void sendWithId(SseEmitter emitter, long id, String event, String json)
            throws IOException {
        synchronized (emitter) {
            emitter.send(SseEmitter.event().id(Long.toString(id)).name(event)
                    .data(json, MediaType.APPLICATION_JSON));
        }
    }

    // ── 小工具 ────────────────────────────────────────────────────────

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
