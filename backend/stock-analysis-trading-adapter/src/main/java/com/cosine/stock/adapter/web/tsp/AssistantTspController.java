package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.analysis.StockLevelsQryExe;
import com.cosine.stock.app.backtest.BacktestRunsExe;
import com.cosine.stock.app.market.executor.SectorRotationExe;
import com.cosine.stock.app.screener.ScreenerHitEvalExe;
import com.cosine.stock.app.ai.ModelFactory;
import com.cosine.stock.app.ai.assistant.AssistantChatExe;
import com.cosine.stock.app.ai.assistant.AssistantEvents;
import com.cosine.stock.app.ai.assistant.AssistantSessionStore;
import com.cosine.stock.app.ai.assistant.AssistantToolCatalog;
import com.cosine.stock.app.ai.assistant.AssistantToolGateway;
import com.cosine.stock.app.ai.assistant.PendingActions;
import com.cosine.stock.app.data.executor.DataStatusQryExe;
import com.cosine.stock.app.factor.FactorPanelLoader;
import com.cosine.stock.app.kline.executor.KlineDailyQryExe;
import com.cosine.stock.app.market.executor.IndexQuoteQryExe;
import com.cosine.stock.app.market.executor.OverviewQryExe;
import com.cosine.stock.app.monitor.AbnormalViewExe;
import com.cosine.stock.app.monitor.LotExe;
import com.cosine.stock.app.pipeline.PipelineJobRunner;
import com.cosine.stock.app.realtime.executor.MinuteKlineQryExe;
import com.cosine.stock.app.regime.RegimeBuilderExe;
import com.cosine.stock.app.research.ResearchArtifactStore;
import com.cosine.stock.app.strategy.StrategyLibrary;
import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.realtime.executor.SnapshotFetchExe;
import com.cosine.stock.app.screener.ScreenerRunExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.app.watchlist.WatchlistExe;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.financial.FinancialTableStore;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;
import com.cosine.stock.app.watchlist.WatchlistQuoteQryExe;
import com.cosine.stock.client.exception.AssistantErrors;
import com.cosine.stock.infrastructure.config.DataProperties;

import io.agentscope.core.model.Model;

import jakarta.annotation.PreDestroy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

/**
 * AI 对话助手（TSP {@code app/custom/assistant/} 六端点对偶）。
 *
 * <p><b>为什么必须做</b>：vendor 前端把助手挂在全站常驻位置
 * （{@code layout.navigation.extra} 悬浮球 + {@code layout.header.quick} 页头入口，
 * 无 feature flag），后端缺端点时用户点开抽屉发消息即 404。属
 * {@code docs/upstream/unported-endpoints.md} 的 LIVE 缺口。
 *
 * <pre>
 * GET  /api/custom/assistant/status                    → {configured, provider, model, supports_tools}
 * GET  /api/custom/assistant/suggests                  → {suggests:[{id,group,label,prompt}]}
 * POST /api/custom/assistant/chat                      → application/x-ndjson 事件流
 * GET  /api/custom/assistant/sessions                  → {sessions, activeId}
 * PUT  /api/custom/assistant/sessions                  → {ok, sessions:n}
 * POST /api/custom/assistant/actions/{callId}/decision → {ok, call_id, decision}
 * </pre>
 *
 * <p><b>NDJSON 而不是 SSE</b>：前端 {@code client.ts} 用 {@code res.body.getReader()} +
 * {@code split('\n')} + {@code JSON.parse} 手写行解析，不发 {@code Accept: text/event-stream}。
 * 用 SSE 的 {@code event:/data:} 帧它会解析失败并静默丢弃每一行（对话变成空转）。
 *
 * <p><b>{@code ResponseBodyEmitter(0L)} 而不是 {@code SseBufferPump}</b>：后者是
 * 「内存缓冲 + 200ms 轮询 + 游标回放」模型，会给首字加至少 200ms 延迟、事件先堆内存，
 * 且其注释明确「泵中断任务继续」——客户端断连后生成不会停。这里用直通 emitter：
 * 每 fragment 显式 mediaType 后由 MVC 自动 flush，{@code onCompletion/onTimeout} 里
 * 取消生成任务。{@code 0L} 必写——本仓未配 {@code spring.mvc.async.request-timeout}，
 * 不显式声明会回落到 Tomcat 30 秒默认超时，长对话被中途掐断。
 */
@RestController
@RequestMapping("/api/custom/assistant")
public class AssistantTspController {

    private static final Logger log = LoggerFactory.getLogger(AssistantTspController.class);
    private static final MediaType NDJSON = MediaType.parseMediaType("application/x-ndjson");

    /** 每用户并发流上限（照 BacktestTspController 的 SSE 治理惯例）。 */
    private static final int MAX_STREAMS_PER_USER = 4;
    /** 空闲心跳间隔：推理模型思考期流上可能数分钟零字节，反代按空闲超时切连接。 */
    private static final long HEARTBEAT_MILLIS = 15_000L;

    private final ObjectProvider<Model> modelProvider;
    private final boolean aiConfigured;
    private final String aiProvider;
    private final String aiModelName;

    private final PendingActions pendingActions = new PendingActions();
    private final AssistantSessionStore sessionStore;
    private final UserContextResolver users;

    private final SnapshotCache snapshotCache;
    private final SnapshotFetchExe snapshotFetchExe;
    private final KlineDailyQryExe klineDailyQryExe;
    private final OverviewQryExe overviewQryExe;
    private final IndexQuoteQryExe indexQuoteQryExe;
    private final WatchlistQuoteQryExe watchlistQuoteQryExe;
    private final WatchlistExe watchlistExe;
    private final AbnormalViewExe abnormalViewExe;
    private final LotExe lotExe;
    private final ScreenerRunExe screenerRunExe;
    private final FactorPanelLoader factorPanelLoader;
    private final DataStatusQryExe dataStatusQryExe;
    private final PipelineJobRunner pipelineJobRunner;
    private final RegimeBuilderExe regimeBuilderExe;
    private final StrategyLibrary strategyLibrary;
    private final ResearchArtifactStore artifactStore;
    private final BacktestRunsExe backtestRunsExe;
    private final ScreenerHitEvalExe hitEvalExe;
    private final DataProperties dataProperties;
    /** M56 附图数据面/名称面：透传工具网关（get_stock_quote 分时小图 + instruments 真名）。 */
    private final MinuteKlineQryExe minuteKlineQryExe;
    private final ParquetInstrumentsRepository instruments;
    /** M58 二次扩容：透传工具网关（个股关键价位/板块轮动/数据任务状态）。 */
    private final StockLevelsQryExe stockLevelsQryExe;
    private final SectorRotationExe sectorRotationExe;
    private final PipelineJobStore jobStore;
    /** M59：透传工具网关（财务本地表 + 扩展数据表）。 */
    private final FinancialTableStore financialTableStore;
    private final ExtDataStore extDataStore;
    private final com.cosine.stock.app.market.executor.BoardFlowQryExe boardFlowQryExe;
    private final com.cosine.stock.app.market.executor.IndexMinuteQryExe indexMinuteQryExe;
    private final com.cosine.stock.app.market.executor.FuturesViewExe futuresViewExe;

    private final Map<String, AtomicLong> openStreams = new ConcurrentHashMap<>();
    private final ExecutorService streamExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("assistant-chat-", 0).factory());

    public AssistantTspController(ObjectProvider<Model> modelProvider,
                                  @Value("${AI_API_KEY:}") String apiKey,
                                  @Value("${AI_BASE_URL:}") String baseUrl,
                                  @Value("${AI_MODEL_NAME:}") String modelName,
                                  AssistantSessionStore sessionStore,
                                  UserContextResolver users,
                                  SnapshotCache snapshotCache,
                                  SnapshotFetchExe snapshotFetchExe,
                                  KlineDailyQryExe klineDailyQryExe,
                                  OverviewQryExe overviewQryExe,
                                  IndexQuoteQryExe indexQuoteQryExe,
                                  WatchlistQuoteQryExe watchlistQuoteQryExe,
                                  WatchlistExe watchlistExe,
                                  AbnormalViewExe abnormalViewExe,
                                  LotExe lotExe,
                                  ScreenerRunExe screenerRunExe,
                                  FactorPanelLoader factorPanelLoader,
                                  DataStatusQryExe dataStatusQryExe,
                                  PipelineJobRunner pipelineJobRunner,
                                  RegimeBuilderExe regimeBuilderExe,
                                  StrategyLibrary strategyLibrary,
                                  ResearchArtifactStore artifactStore,
                                  BacktestRunsExe backtestRunsExe,
                                  ScreenerHitEvalExe hitEvalExe,
                                  MinuteKlineQryExe minuteKlineQryExe,
                                  ParquetInstrumentsRepository instruments,
                                  StockLevelsQryExe stockLevelsQryExe,
                                  SectorRotationExe sectorRotationExe,
                                  PipelineJobStore jobStore,
                                  FinancialTableStore financialTableStore,
                                  ExtDataStore extDataStore,
                                  com.cosine.stock.app.market.executor.BoardFlowQryExe boardFlowQryExe,
                                  com.cosine.stock.app.market.executor.IndexMinuteQryExe indexMinuteQryExe,
                                  com.cosine.stock.app.market.executor.FuturesViewExe futuresViewExe,
                                  DataProperties dataProperties) {
        this.modelProvider = modelProvider;
        // 与 AiPingQryExe 同口径：直读 env，三变量齐备才算配置（agentscope starter 在
        // AI_* 缺失时也会装配空 key Model bean——只判 model==null 不够）
        this.aiConfigured = ModelFactory.isConfigured(apiKey, baseUrl, modelName);
        this.aiProvider = "openai_compat";
        this.aiModelName = modelName == null ? "" : modelName.trim();
        this.sessionStore = sessionStore;
        this.users = users;
        this.snapshotCache = snapshotCache;
        this.snapshotFetchExe = snapshotFetchExe;
        this.klineDailyQryExe = klineDailyQryExe;
        this.overviewQryExe = overviewQryExe;
        this.indexQuoteQryExe = indexQuoteQryExe;
        this.watchlistQuoteQryExe = watchlistQuoteQryExe;
        this.watchlistExe = watchlistExe;
        this.abnormalViewExe = abnormalViewExe;
        this.lotExe = lotExe;
        this.screenerRunExe = screenerRunExe;
        this.factorPanelLoader = factorPanelLoader;
        this.dataStatusQryExe = dataStatusQryExe;
        this.pipelineJobRunner = pipelineJobRunner;
        this.regimeBuilderExe = regimeBuilderExe;
        this.strategyLibrary = strategyLibrary;
        this.artifactStore = artifactStore;
        this.backtestRunsExe = backtestRunsExe;
        this.hitEvalExe = hitEvalExe;
        this.minuteKlineQryExe = minuteKlineQryExe;
        this.instruments = instruments;
        this.stockLevelsQryExe = stockLevelsQryExe;
        this.sectorRotationExe = sectorRotationExe;
        this.jobStore = jobStore;
        this.financialTableStore = financialTableStore;
        this.extDataStore = extDataStore;
        this.boardFlowQryExe = boardFlowQryExe;
        this.indexMinuteQryExe = indexMinuteQryExe;
        this.futuresViewExe = futuresViewExe;
        this.dataProperties = dataProperties;
    }

    @PreDestroy
    void shutdown() {
        streamExecutor.shutdownNow();
    }

    /**
     * 供应商配置状态（前端门控：{@code configured=false} 时空会话页出「AI 未配置」告警卡，
     * {@code supports_tools=false} 时禁用输入框）。
     *
     * <p>{@code supports_tools} 与 {@code configured} 同值——对齐上游
     * （{@code routes.py} 就是 {@code supports_tools: configured}）：本仓只接
     * OpenAI 兼容模型，能配置即支持工具调用。
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configured", aiConfigured);
        body.put("provider", aiProvider);
        body.put("model", aiModelName);
        body.put("supports_tools", aiConfigured);
        return body;
    }

    /** 空会话快捷指令；只列已实现工具能回答的方向（偏差见 m10b-deviations）。 */
    @GetMapping("/suggests")
    public Map<String, Object> suggests() {
        return Map.of("suggests", AssistantToolCatalog.SUGGESTS);
    }

    /**
     * 对话流（NDJSON）。每行一个事件，空闲 15 秒插 {@code {"type":"ping"}}。
     *
     * <p>客户端断连 → {@code onCompletion/onTimeout/onError} 取消生成任务
     * （上游 {@code chat_service} 的 {@code task.cancel()} 同语义）。
     */
    @PostMapping(value = "/chat", produces = "application/x-ndjson")
    public ResponseEntity<ResponseBodyEmitter> chat(@RequestBody(required = false) Map<String, Object> body) {
        String username = users.currentUsername();
        long userId = users.currentUserId();

        AtomicLong counter = openStreams.computeIfAbsent(username, k -> new AtomicLong());
        if (counter.incrementAndGet() > MAX_STREAMS_PER_USER) {
            counter.decrementAndGet();
            throw new BizException(AssistantErrors.QUOTA_EXCEEDED,
                    "对话流并发数超限（每用户 ≤ " + MAX_STREAMS_PER_USER + "）");
        }

        List<Map<String, Object>> history = historyOf(body);
        @SuppressWarnings("unchecked")
        Map<String, Object> context = body != null && body.get("context") instanceof Map<?, ?> raw
                ? (Map<String, Object>) raw : null;

        ResponseBodyEmitter emitter = new ResponseBodyEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);
        Runnable release = () -> {
            if (closed.compareAndSet(false, true)) {
                counter.decrementAndGet();
            }
        };

        // 工具网关在请求线程构造：属主 username/userId 在此固化（虚拟线程无 SecurityContext）
        AssistantToolGateway gateway = new AssistantToolGateway(username, userId, dataProperties,
                snapshotCache, snapshotFetchExe, klineDailyQryExe, overviewQryExe, indexQuoteQryExe,
                watchlistQuoteQryExe, watchlistExe, abnormalViewExe, lotExe, screenerRunExe,
                factorPanelLoader, dataStatusQryExe, pipelineJobRunner, regimeBuilderExe,
                strategyLibrary, artifactStore, backtestRunsExe, hitEvalExe,
                minuteKlineQryExe, instruments,
                stockLevelsQryExe, sectorRotationExe, jobStore,
                financialTableStore, extDataStore,
                boardFlowQryExe, indexMinuteQryExe, futuresViewExe);
        AssistantChatExe chatExe = new AssistantChatExe(
                modelProvider.getIfAvailable(), aiConfigured, pendingActions);

        Future<?> task = streamExecutor.submit(() -> {
            AtomicLong lastSend = new AtomicLong(System.nanoTime());
            try {
                chatExe.chat(history, context, gateway, line -> {
                    trySend(emitter, line);
                    lastSend.set(System.nanoTime());
                });
            } catch (Throwable e) {
                // M130：Error（NoClassDefFoundError 等）此前穿透 catch(Exception)——
                // finally 里仍会 complete，但客户端拿不到 error/done 终态，只能等超时。
                log.warn("assistant chat failed: {}", e.toString());
                trySend(emitter, "{\"type\":\"error\",\"kind\":\"model\",\"message\":\"对话生成失败\"}\n");
                trySend(emitter, "{\"type\":\"done\"}\n");
            } finally {
                try {
                    emitter.complete();
                } catch (RuntimeException ignored) {
                    // 客户端已断开：complete 会抛，属正常路径
                }
                release.run();
            }
        });

        // 心跳：独立虚拟线程，空闲超 15s 补一行 ping（不能塞进 chatExe 的同步循环——
        // 模型思考期该循环正阻塞在 stream().block() 上）
        Future<?> heartbeat = streamExecutor.submit(() -> {
            long lastPing = System.nanoTime();
            while (!task.isDone() && !closed.get()) {
                try {
                    TimeUnit.MILLISECONDS.sleep(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                long now = System.nanoTime();
                if (now - lastPing >= TimeUnit.MILLISECONDS.toNanos(HEARTBEAT_MILLIS)) {
                    if (!trySend(emitter, AssistantEvents.PING + "\n")) {
                        return;   // 写入失败 = 连接已断，停止心跳
                    }
                    lastPing = now;
                }
            }
        });

        Runnable cancel = () -> {
            task.cancel(true);
            heartbeat.cancel(true);
            release.run();
        };
        emitter.onCompletion(cancel);
        emitter.onTimeout(cancel);
        emitter.onError(e -> cancel.run());

        return ResponseEntity.ok()
                .contentType(NDJSON)
                .header("Cache-Control", "no-cache")
                .header("X-Accel-Buffering", "no")
                .body(emitter);
    }

    /** 会话历史（camelCase 载荷：{@code activeId} 不是 {@code active_id}）。 */
    @GetMapping("/sessions")
    public Map<String, Object> sessions() {
        return sessionStore.load(users.currentUserId());
    }

    /** 会话历史整体保存（前端防抖 1.5s 写入，只认 {@code activeId}）。 */
    @PutMapping("/sessions")
    public Map<String, Object> saveSessions(@RequestBody(required = false) Map<String, Object> body) {
        int kept = sessionStore.save(users.currentUserId(), body == null ? Map.of() : body);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("sessions", kept);
        return out;
    }

    /**
     * 动作/轮次确认决策。未知或已过期 {@code callId} → <b>404</b>：
     * 前端收到非 2xx 会把确认卡置为 denied，200 会让它一直挂着。
     */
    @PostMapping("/actions/{callId}/decision")
    public Map<String, Object> decide(@PathVariable String callId,
                                      @RequestBody(required = false) Map<String, Object> body) {
        boolean approve = body != null && Boolean.TRUE.equals(body.get("approve"));
        String decision = pendingActions.resolve(callId, approve);
        if (decision == null) {
            throw AssistantErrors.actionNotFound();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("call_id", callId);
        out.put("decision", decision);
        return out;
    }

    // ── 内部 ────────────────────────────────────────────────────────

    /** 写入一行；连接已断返回 false（不抛——断连是正常路径，不该污染日志）。 */
    private static boolean trySend(ResponseBodyEmitter emitter, String line) {
        try {
            emitter.send(line, NDJSON);
            return true;
        } catch (IOException | IllegalStateException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> historyOf(Map<String, Object> body) {
        if (body == null || !(body.get("messages") instanceof List<?> raw)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : raw) {
            if (item instanceof Map<?, ?> map) {
                out.add((Map<String, Object>) map);
            }
        }
        return out;
    }
}
