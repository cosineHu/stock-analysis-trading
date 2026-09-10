package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.client.util.SafeEcho;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.mining.MiningAutoScreenExe;
import com.cosine.stock.app.mining.MiningAvailabilityExe;
import com.cosine.stock.app.mining.MiningCandidatePromotionExe;
import com.cosine.stock.app.mining.MiningResultProjector;
import com.cosine.stock.app.mining.MiningRunExe;
import com.cosine.stock.app.mining.MiningRunRegistry;
import com.cosine.stock.app.mining.MiningRunRegistry.MiningRun;
import com.cosine.stock.app.mining.MiningRunRegistry.RunEvent;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository;
import com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository.MiningRunRow;
import com.cosine.stock.infrastructure.storage.mining.MiningScheduleRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * mining 端点翻正（票 M4.5-04；api-contract §2.8 mining 段 + TSP api/mining.py
 * 形状对齐）。POST /runs 创建（校验 fail-closed → 签名去重 400 → 配额 429 →
 * launch）；GET /runs 列表（PG 分页本人）；GET /runs/{id} 详情；GET
 * /runs/{id}/events SSE（progress + 六终态 + Last-Event-ID 游标续传 + 15s 心跳，
 * M4 events 泵同款）；POST /runs/{id}/cancel 协作取消；GET /runs/{id}/result
 * 候选投影 + 达标门。
 *
 * <p>隔离与噪音：跨用户/不存在 run 一律 404（{@link MiningErrors#RUN_NOT_FOUND}，
 * 不泄露存在性）；队列状态语义（6 终态）与 worker/索引面一致；auto 初筛、
 * promote/publish、config、availability 归票05（本类保留 501 占位）。
 */
@RestController
@RequestMapping("/api/backtest/mining")
public class MiningTspController {

    private static final Logger log = LoggerFactory.getLogger(MiningTspController.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    /** SSE 泵参数（TSP _SSE_POLL_SECONDS=0.5 / _SSE_HEARTBEAT_SECONDS=15 镜像）。 */
    private static final long SSE_HEARTBEAT_MILLIS = 15_000;
    private static final long SSE_POLL_MILLIS = 500;

    private static final String NOT_ENABLED_DETAIL =
            "因子挖掘（mining）功能未启用（该端点归 M4.5 后续票），当前版本无此功能";

    /** 成功终态族（result 可投影 / summary compact 可回显）。 */
    private static final Set<String> SUCCESS_STATUSES = Set.of(
            MiningRunIndexRepository.STATUS_SUCCEEDED,
            MiningRunIndexRepository.STATUS_SUCCEEDED_BUDGET_EXHAUSTED);

    private final MiningRunExe exe;
    private final MiningRunRegistry registry;
    private final MiningRunIndexRepository indexRepository;
    private final MiningResultProjector projector;
    private final MiningAutoScreenExe autoScreen;
    private final MiningAvailabilityExe availabilityExe;
    private final MiningCandidatePromotionExe promotion;
    private final MiningScheduleRepository scheduleRepository;
    private final UserContextResolver users;

    /** SSE 泵线程（每连接一虚拟线程：游标回放 + 心跳 + 终态收流）。 */
    private final ExecutorService pumpExecutor;

    public MiningTspController(MiningRunExe exe, MiningRunRegistry registry,
                               MiningRunIndexRepository indexRepository,
                               MiningResultProjector projector,
                               MiningAutoScreenExe autoScreen,
                               MiningAvailabilityExe availabilityExe,
                               MiningCandidatePromotionExe promotion,
                               MiningScheduleRepository scheduleRepository,
                               UserContextResolver users) {
        this.exe = exe;
        this.registry = registry;
        this.indexRepository = indexRepository;
        this.projector = projector;
        this.autoScreen = autoScreen;
        this.availabilityExe = availabilityExe;
        this.promotion = promotion;
        this.scheduleRepository = scheduleRepository;
        this.users = users;
        ThreadFactory factory = Thread.ofVirtual().name("mining-sse-pump-", 0).factory();
        this.pumpExecutor = Executors.newThreadPerTaskExecutor(factory);
    }

    @PreDestroy
    public void shutdown() {
        pumpExecutor.shutdownNow();
    }

    // ─────────────────────────────────────────────── 列表 / 创建

    /** 任务列表（本人，PG 分页 created_at DESC；TSP list_runs 同限）。 */
    @GetMapping("/runs")
    public Map<String, Object> runs(@RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > 200) {
            throw new BizException(MiningErrors.PARAM_INVALID, "limit 必须在 1..200 内: " + limit);
        }
        List<Map<String, Object>> items = indexRepository
                .findByUser(users.currentUserId(), 0, limit).stream()
                .map(this::projectRow).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        return body;
    }

    /** 发起挖掘（TSP start_run：校验 fail-closed → 签名去重 → 配额 → launch）。 */
    @PostMapping("/runs")
    public Map<String, Object> createRun(@RequestBody Map<String, Object> body) {
        long userId = users.currentUserId();
        boolean force = Boolean.TRUE.equals(body.get("force"));
        String runId = exe.submit(userId, body, "manual", force);
        MiningRun run = requireRun(userId, runId);
        Map<String, Object> out = projectRun(run);
        out.put("reused", false);   // 本仓未做成功复用（TSP reused 键形状对齐）
        return out;
    }

    // ─────────────────────────────────────────────── 详情 / 取消 / 结果 / SSE

    @GetMapping("/runs/{runId}")
    public Map<String, Object> run(@PathVariable String runId) {
        return projectRunOrRow(users.currentUserId(), runId);
    }

    /** 协作取消（TSP cancel_run：未终态同用户 → 写取消信号文件返回投影）。 */
    @PostMapping("/runs/{runId}/cancel")
    public Map<String, Object> cancel(@PathVariable String runId) {
        long userId = users.currentUserId();
        MiningRun run = requireRun(userId, runId);
        if (run.done()) {
            throw new BizException(MiningErrors.RUN_STATE_INVALID,
                    "run 已终态不可取消（status=" + run.status() + "）");
        }
        if (!exe.cancel(userId, runId)) {
            throw new BizException(MiningErrors.RUN_STATE_INVALID,
                    "run 取消失败（状态机白名单外）");
        }
        return projectRun(run);
    }

    /**
     * result 投影（TSP get_result：非终态 409 / 失败终态 422 / 成功 → 候选 + 达标门
     * + correlation/regimes/folds/telemetry）。artifact 由 worker 产物 parquet
     * 读回（{@link MiningResultProjector}——Java 真实消费上游产物）。
     */
    @GetMapping("/runs/{runId}/result")
    public Object result(@PathVariable String runId) {
        MiningRun run = requireRun(users.currentUserId(), runId);
        String status = run.status();
        if (!SUCCESS_STATUSES.contains(status)) {
            int code = isTerminal(status) ? 422 : 409;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("detail", "mining result is unavailable for status " + status);
            return ResponseEntity.status(code).body(body);
        }
        return projector.project(run);
    }

    /**
     * 事件流 SSE（TSP stream_events 镜像）：Last-Event-ID 游标续传（新连接 0 从头
     * 回放）；queued/running/cancelling/progress + 六终态；15s 心跳；终态补发后收流。
     */
    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String runId,
                             @RequestHeader(value = "Last-Event-ID", required = false)
                             String lastEventId) {
        long userId = users.currentUserId();
        MiningRun run = requireRun(userId, runId);
        long cursor = parseCursor(lastEventId);
        SseEmitter emitter = new SseEmitter(0L);
        pumpExecutor.execute(() -> pumpEvents(emitter, run, cursor));
        emitter.onCompletion(() -> { });
        emitter.onTimeout(() -> emitter.complete());
        emitter.onError(error -> emitter.completeWithError(error));
        return emitter;
    }

    // ─────────────────────────────────────────────── SSE 泵

    private void pumpEvents(SseEmitter emitter, MiningRun run, long cursor) {
        long lastSend = System.currentTimeMillis();
        boolean terminalSent = false;
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().comment("connected").reconnectTime(3000));
            }
            while (true) {
                List<RunEvent> events = registry.eventsFrom(run, cursor);
                for (RunEvent event : events) {
                    cursor = event.id();
                    String eventName = event.name();
                    JsonNode payload = event.payload();
                    Map<String, Object> data = new LinkedHashMap<>();
                    if (payload != null && payload.isObject()) {
                        payload.fields().forEachRemaining(entry -> data.put(entry.getKey(),
                                jsonValue(entry.getValue())));
                    } else if (payload != null) {
                        data.put("value", payload.asText());
                    }
                    if (isTerminal(eventName)) {
                        data.putIfAbsent("status", eventName);
                        terminalSent = true;
                    }
                    sendEvent(emitter, eventName, data);
                    lastSend = System.currentTimeMillis();
                }
                if (run.done()) {
                    if (!terminalSent) {
                        // 游标已越过终态事件的补发（TSP 同款：终态收流必达客户端）
                        sendEvent(emitter, run.terminalStatus(), terminalPayload(run));
                    }
                    synchronized (emitter) {
                        emitter.complete();
                    }
                    return;
                }
                if (System.currentTimeMillis() - lastSend >= SSE_HEARTBEAT_MILLIS) {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().comment("heartbeat"));
                    }
                    lastSend = System.currentTimeMillis();
                }
                TimeUnit.MILLISECONDS.sleep(SSE_POLL_MILLIS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();     // 连接方断开：pump 取消（任务继续）
        } catch (IOException | IllegalStateException e) {
            emitter.completeWithError(e);           // 客户端断开：注释 emitter
        } catch (Exception e) {
            log.error("mining SSE pump failed: run={}", run.runId(), e);
            emitter.completeWithError(e);
        }
    }

    private static void sendEvent(SseEmitter emitter, String event, Map<String, Object> data)
            throws IOException {
        String json;
        try {
            json = JSON.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            json = "{}";
        }
        synchronized (emitter) {
            emitter.send(SseEmitter.event().name(event)
                    .data(json, MediaType.APPLICATION_JSON));
        }
    }

    /** 终态补发载荷（TSP：{status, message: error}；worker result 含 status/error）。 */
    private static Map<String, Object> terminalPayload(MiningRun run) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", run.terminalStatus());
        if (run.summary() != null && run.summary().hasNonNull("error")) {
            payload.put("message", run.summary().get("error").asText());
        }
        return payload;
    }

    private static long parseCursor(String lastEventId) {
        if (lastEventId == null || lastEventId.isEmpty()) {
            return 0;
        }
        try {
            long cursor = Long.parseLong(lastEventId.trim());
            if (cursor < 0) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "Last-Event-ID must be non-negative");
            }
            return cursor;
        } catch (NumberFormatException e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "Last-Event-ID must be an integer");
        }
    }

    // ─────────────────────────────────────────────── 投影（TSP _project_run 镜像）

    /** 内存 run 投影（实时面：内存概貌覆盖 PG 兜底）。 */
    private Map<String, Object> projectRun(MiningRun run) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", run.runId());
        out.put("signature", run.signature());
        out.put("status", run.status());
        // Jackson3（SB4 默认）序列化 Jackson2 JsonNode 会产出空对象——统一转 Map
        out.put("request", objectValue(parse(run.requestJson())));
        out.put("source", run.source());
        out.put("created_at", iso(run.createdAt()));
        out.put("updated_at", iso(run.done() ? run.finishTimestamp() : run.createdAt()));
        out.put("started_at", run.startedAt() == 0 ? null : iso(run.startedAt()));
        out.put("finished_at", run.done() ? iso(run.finishTimestamp()) : null);
        out.put("data_as_of", stringAt(run.summary(), "data_as_of"));
        out.put("progress", lastProgress(run));
        out.put("error", stringAt(run.summary(), "error"));
        out.put("summary", SUCCESS_STATUSES.contains(run.status())
                ? projector.summaryCompact(run.summary()) : null);
        return out;
    }

    /** PG 索引行投影（列表/重启兜底面：started_at/finished_at 无列 → null）。 */
    private Map<String, Object> projectRow(MiningRunRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        JsonNode summary = parse(row.summaryJson());
        out.put("run_id", row.runId());
        out.put("signature", row.signature());
        out.put("status", row.status());
        out.put("request", objectValue(parse(row.requestJson())));
        out.put("source", row.source());
        out.put("created_at", iso(row.createdAt()));
        out.put("updated_at", iso(row.updatedAt()));
        out.put("started_at", null);
        out.put("finished_at", null);
        out.put("data_as_of", stringAt(summary, "data_as_of"));
        out.put("progress", lastProgressFrom(summary));
        out.put("error", stringAt(summary, "error"));
        out.put("summary", SUCCESS_STATUSES.contains(row.status())
                ? projector.summaryCompact(summary) : null);
        return out;
    }

    /** 内存 run 或 PG 行（内存优先实时面；两者皆缺 → 404 不泄露存在性）。 */
    private Map<String, Object> projectRunOrRow(long userId, String runId) {
        Optional<MiningRun> run = registry.find(userId, runId);
        if (run.isPresent()) {
            return projectRun(run.get());
        }
        Optional<MiningRunRow> row = indexRepository.findByUserAndRun(userId, runId);
        return row.map(this::projectRow).orElseThrow(() -> notFound());
    }

    /** 内存 run（隔离谓词：跨用户/不存在 → 404）。 */
    private MiningRun requireRun(long userId, String runId) {
        return registry.find(userId, runId).orElseThrow(MiningTspController::notFound);
    }

    private static BizException notFound() {
        return new BizException(MiningErrors.RUN_NOT_FOUND, "mining run not found");
    }

    // ─────────────────────────────────────────────── 投影小工具

    /** 最后一个 progress 事件载荷（TSP progress 面；无 → null）。 */
    private static Map<String, Object> lastProgress(MiningRun run) {
        Map<String, Object> out = null;
        for (RunEvent event : run.eventHistory()) {
            if ("progress".equals(event.name())) {
                out = objectValue(event.payload());
            }
        }
        return out;
    }

    /** PG 兜底：summary 内嵌 progress（worker 实时写 summary 镜像）。 */
    private static Map<String, Object> lastProgressFrom(JsonNode summary) {
        JsonNode progress = summary == null ? null : summary.get("progress");
        return progress != null && progress.isObject()
                ? objectValue(progress) : null;
    }

    private static Map<String, Object> objectValue(JsonNode node) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.fields().forEachRemaining(entry -> out.put(entry.getKey(),
                    jsonValue(entry.getValue())));
        }
        return out;
    }

    private static String stringAt(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        return value.asText();
    }

    private static Object jsonValue(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isTextual()) {
            return value.asText();
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            return value.isIntegralNumber() ? value.asLong() : value.asDouble();
        }
        if (value.isArray()) {
            List<Object> out = new ArrayList<>();
            value.forEach(item -> out.add(jsonValue(item)));
            return out;
        }
        if (value.isObject()) {
            return objectValue(value);
        }
        return value.asText();
    }

    private static boolean booleanOf(Object value) {
        return value instanceof Boolean b && b;
    }

    private static int intOf(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Integer intOrNull(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String strOf(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    private static JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    private static String iso(long epochMillis) {
        return java.time.format.DateTimeFormatter.ISO_INSTANT
                .format(Instant.ofEpochMilli(epochMillis));
    }

    /** ISO 日期解析（空 → null；非法 → 400 fail-closed，MiningRunExe 同款）。 */
    private static LocalDate parseDate(String value, String key) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    key + " 必须为 ISO YYYY-MM-DD 格式: " + value);
        }
    }

    /** auto 请求费率/区间键透传（缺省值由 submit 的 fail-closed 校验面填充）。 */
    private static void copyIfPresent(Map<String, Object> from, Map<String, Object> to,
                                      String key) {
        Object value = from.get(key);
        if (value != null) {
            to.put(key, value);
        }
    }

    private static String iso(Instant instant) {
        return instant == null ? null
                : java.time.format.DateTimeFormatter.ISO_INSTANT.format(instant);
    }

    private static boolean isTerminal(String status) {
        return status != null && (status.startsWith("succeeded")
                || status.startsWith("cancelled")
                || status.startsWith("failed")
                || status.startsWith("interrupted")
                || status.startsWith("skipped_")
                || SET_TERMINAL.contains(status));
    }

    private static final Set<String> SET_TERMINAL = Set.of(
            MiningRunIndexRepository.STATUS_SUCCEEDED,
            MiningRunIndexRepository.STATUS_SUCCEEDED_BUDGET_EXHAUSTED,
            MiningRunIndexRepository.STATUS_FAILED,
            MiningRunIndexRepository.STATUS_CANCELLED,
            MiningRunIndexRepository.STATUS_INTERRUPTED,
            MiningRunIndexRepository.STATUS_SKIPPED_PREREQUISITE);

    // ─────────────────────────────────────────────── 未启用态占位（票05）

    /**
     * 调度配置（票 M4.5 遗留顺路：V23 单行表持久面 + 静态门槛面）——三键来自
     * mining_schedule（PATCH /config 保存，周度调度器消费面未实现见 V23 头注），
     * gates/max_auto_pool/screen_window_days 为静态门槛如实声明。
     */
    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> body = new LinkedHashMap<>(scheduleRepository.load());
        Map<String, Object> gates = new LinkedHashMap<>();
        MiningAutoScreenExe.SCREEN_GATES.forEach((name, gate) -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("min_abs_ic", gate.minAbsIc());
            view.put("min_abs_ir", gate.minAbsIr());
            view.put("min_abs_t", gate.minAbsT());
            view.put("max_q", gate.maxQ());
            gates.put(name, view);
        });
        body.put("gates", gates);
        body.put("max_auto_pool", MiningAutoScreenExe.MAX_AUTO_POOL);
        body.put("screen_window_days", MiningAutoScreenExe.SCREEN_WINDOW_DAYS);
        return body;
    }

    /**
     * 调度配置保存（TSP update_mining_schedule 同语义：部分键可选、至少一键；
     * weekday 0..4、预算档 balanced/strict——exploratory 不入调度）。fail-closed
     * 400（TSP ValueError 同语义）。
     */
    @PatchMapping("/config")
    public Map<String, Object> patchConfig(@RequestBody Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "至少需要一项调度配置字段");
        }
        Map<String, Object> current = scheduleRepository.load();
        boolean enabled = booleanOf(current.get("mining_schedule_enabled"));
        int weekday = intOf(current.get("mining_schedule_weekday"),
                MiningScheduleRepository.DEFAULT_WEEKDAY);
        String profile = strOf(current.get("mining_schedule_budget_profile"),
                MiningScheduleRepository.DEFAULT_BUDGET_PROFILE);
        if (body.containsKey("mining_schedule_enabled")) {
            Object value = body.get("mining_schedule_enabled");
            if (!(value instanceof Boolean b)) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "mining_schedule_enabled 必须为布尔: "
                                + SafeEcho.sanitize(String.valueOf(value)));
            }
            enabled = b;
        }
        if (body.containsKey("mining_schedule_weekday")) {
            Integer parsed = intOrNull(body.get("mining_schedule_weekday"));
            if (parsed == null || parsed < 0 || parsed > 4) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "mining_schedule_weekday 必须在 0..4 内: "
                                + SafeEcho.sanitize(String.valueOf(body.get("mining_schedule_weekday"))));
            }
            weekday = parsed;
        }
        if (body.containsKey("mining_schedule_budget_profile")) {
            String value = String.valueOf(body.get("mining_schedule_budget_profile"));
            if (!"balanced".equals(value) && !"strict".equals(value)) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "mining_schedule_budget_profile 必须为 balanced 或 strict: "
                                + SafeEcho.sanitize(value));
            }
            profile = value;
        }
        scheduleRepository.save(enabled, weekday, profile);
        return config();
    }

    /** 可用性盘点（票 M4.5-05②：enriched 分区如实 + 档位折需求，eligible 判定）。 */
    @GetMapping("/availability")
    public Map<String, Object> availability(
            @RequestParam(defaultValue = "stock") String asset_type,
            @RequestParam(defaultValue = "balanced") String budget_profile,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end) {
        return availabilityExe.availability(asset_type, budget_profile,
                parseDate(start, "start"), parseDate(end, "end"));
    }

    /**
     * 自动挖掘（票 M4.5-05①：L1 初筛全量因子 → 达标池 → 复用同一条 submit 链，
     * source=auto；无达标因子返回 started=false 不报错——TSP start_auto_run 同语义）。
     */
    @PostMapping("/auto")
    public Map<String, Object> auto(@RequestBody Map<String, Object> body) {
        long userId = users.currentUserId();
        String profile = body.get("budget_profile") == null
                || String.valueOf(body.get("budget_profile")).isBlank()
                ? "balanced" : String.valueOf(body.get("budget_profile"));
        LocalDate end = parseDate(body.get("end") == null ? null
                : String.valueOf(body.get("end")), "end");
        LocalDate today = LocalDate.now();
        LocalDate effectiveEnd = end == null ? today : end;
        boolean force = Boolean.TRUE.equals(body.get("force"));
        String assetType = body.get("asset_type") == null
                || String.valueOf(body.get("asset_type")).isBlank()
                ? "stock" : String.valueOf(body.get("asset_type"));
        LocalDate start = parseDate(body.get("start") == null ? null
                : String.valueOf(body.get("start")), "start");
        Map<String, Object> screening = autoScreen.screen(assetType, start, effectiveEnd, profile);
        @SuppressWarnings("unchecked")
        List<String> pool = (List<String>) screening.get("pool");
        if (pool == null || pool.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("started", false);
            out.put("reason", "no_qualified_factors");
            out.put("screening", screening);
            return out;
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("factor_names", pool);
        request.put("strategy_ids", List.of());
        request.put("asset_type", assetType);
        copyIfPresent(body, request, "start");
        copyIfPresent(body, request, "end");
        copyIfPresent(body, request, "commission_pct");
        copyIfPresent(body, request, "stamp_tax_pct");
        copyIfPresent(body, request, "slippage_bps");
        copyIfPresent(body, request, "correlation_threshold");
        String runId = exe.submit(userId, request, "auto", force);
        MiningRun run = requireRun(userId, runId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("started", true);
        Map<String, Object> runView = projectRun(run);
        runView.put("reused", false);
        out.put("run", runView);
        out.put("screening", screening);
        return out;
    }

    /** 候选升格（票 M4.5-05④：provenance 幂等——同 signature 重复 promote 不重复入库）。 */
    @PostMapping("/runs/{runId}/candidates/{signature}/promote")
    public Map<String, Object> promote(@PathVariable String runId,
                                       @PathVariable String signature) {
        return promotion.promote(users.currentUserId(), runId, signature);
    }

    /** 候选发布（票 M4.5-05⑤：达标门 409 → 渲染 → py_compile → PG 元数据回写）。 */
    @PostMapping("/runs/{runId}/candidates/{signature}/publish")
    public Map<String, Object> publish(@PathVariable String runId,
                                       @PathVariable String signature) {
        return promotion.publish(users.currentUserId(), runId, signature);
    }

    // （DELETE /runs/{runId} 占位移除：TSP api/mining.py 无此端点、vendored 前端
    //   亦不调用——M4 防御性占位对齐契约后不再需要。）

    private static ResponseEntity<Map<String, Object>> notEnabled() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", NOT_ENABLED_DETAIL);
        body.put("message", NOT_ENABLED_DETAIL);
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED).body(body);
    }
}
