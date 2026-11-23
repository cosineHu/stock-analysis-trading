package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.adapter.web.realtime.SseBufferPump;
import com.cosine.stock.app.guardian.GuardianAdminGate;
import com.cosine.stock.app.guardian.GuardianCheckPolicy;
import com.cosine.stock.app.guardian.GuardianCombinationExe;
import com.cosine.stock.app.guardian.GuardianConfigExe;
import com.cosine.stock.app.guardian.GuardianProfileStore;
import com.cosine.stock.app.guardian.GuardianRunExe;
import com.cosine.stock.app.guardian.GuardianRunRegistry;
import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.GuardianErrors;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository;
import com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import org.springframework.http.MediaType;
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

/**
 * 策略守护 API 面（票05/06/08；路由逐条对偶上游 api/guardian.py + api/lab.py，
 * 前端消费方 StrategyGuardian.tsx 真读键即契约）：
 *
 * <ul>
 *   <li>overview / runs / runs/{id} / runs/{id}(SSE) / adopt / drop / rerun /
 *       run / combinations/scan / combinations/create / config GET+PATCH；</li>
 *   <li>lab/report 聚合只读视图（每段数据源独立降级）；</li>
 *   <li>单飞 409「已有守护复验任务在运行」、隔离谓词 404（GUARDIAN-NF）、
 *       objective 白名单外 400（GUARDIAN-OBJ——本部署 stats 不产的指标不造数）；
 *       combinations/create 真做（票08：composite 执行语义，建议对 fail-closed
 *       校验 + 幂等 + 50 上限 + trailing_reference 基线旁路落）。</li>
 *   <li><b>M107 归属校验</b>：档案池/组合定义/五键配置是<b>全局单份</b>，
 *       写面（adopt/drop/rerun/run/combinations 的 scan 与 create/config PATCH）
 *       过 {@link GuardianAdminGate}（非 ADMIN → 403 GUARDIAN-403）；读面
 *       （overview/runs/SSE/config GET/lab report）保持登录即可。</li>
 * </ul>
 *
 * <p>snake 契约键：投影 map 直用 snake 字面键（无 camel record 序列化面）。
 * 次序契约：profile 列表 updated_at 升序（store 保证）、组合建议 corr 升序截
 * 10（store 保证）、alert = 连续 ≥2 次 watch（GuardianCheckPolicy）。
 */
@RestController
@RequestMapping("/api/backtest")
public class GuardianTspController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long SSE_POLL_MILLIS = 200;
    private static final long SSE_HEARTBEAT_MILLIS = 15_000;

    private final GuardianRunRegistry registry;
    private final GuardianRunExe runExe;
    private final GuardianProfileStore profiles;
    private final GuardianConfigExe config;
    private final GuardianCombinationExe combinationExe;
    private final GuardianAdminGate adminGate;
    private final CompositeStrategyStore compositeStore;
    private final UserContextResolver users;
    private final MiningRunIndexRepository miningRuns;
    private final DataProperties dataProperties;
    private final StrategyRegistry strategyRegistry = StrategyRegistry.withBuiltinDefaults();
    private final ExecutorService pumpExecutor;

    public GuardianTspController(GuardianRunRegistry registry, GuardianRunExe runExe,
                                 GuardianProfileStore profiles, GuardianConfigExe config,
                                 GuardianCombinationExe combinationExe,
                                 GuardianAdminGate adminGate,
                                 CompositeStrategyStore compositeStore,
                                 UserContextResolver users, MiningRunIndexRepository miningRuns,
                                 DataProperties dataProperties) {
        this.registry = registry;
        this.runExe = runExe;
        this.profiles = profiles;
        this.config = config;
        this.combinationExe = combinationExe;
        this.adminGate = adminGate;
        this.compositeStore = compositeStore;
        this.users = users;
        this.miningRuns = miningRuns;
        this.dataProperties = dataProperties;
        ThreadFactory factory = Thread.ofVirtual().name("guardian-sse-pump-", 0).factory();
        this.pumpExecutor = Executors.newThreadPerTaskExecutor(factory);
    }

    @PreDestroy
    public void shutdown() {
        pumpExecutor.shutdownNow();
    }

    // ── overview ──

    /** GET /guardian/overview：档案 + config + active_run + combinations（前端 2s 轮询面）。 */
    @GetMapping("/guardian/overview")
    public Map<String, Object> overview() {
        long userId = users.currentUserId();
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> profile : profiles.listProfiles()) {
            items.add(projectProfile(profile));
        }
        out.put("items", items);
        out.put("config", config.current());
        out.put("active_run", activeRun(userId).orElse(null));
        out.put("combinations", profiles.readCombinations());
        return out;
    }

    // ── 采纳 / 放弃 / 复验 ──

    /**
     * POST /guardian/{strategyId}/adopt：入护（幂等建 trailing_reference 基线，
     * 基线时点=最新 enriched 分区日）+ 入队一次复验（上游 :138-179）。
     */
    @PostMapping("/guardian/{strategyId}/adopt")
    public Map<String, Object> adopt(@PathVariable String strategyId,
                                     @RequestBody(required = false) Map<String, Object> body) {
        adminGate.requireAdmin();   // M107：全局档案池写面
        long userId = users.currentUserId();
        String objective = body == null || body.get("objective") == null
                ? "sharpe" : String.valueOf(body.get("objective"));
        requireObjective(objective);
        requireStrategy(strategyId);
        String latestEnriched = runExe.latestEnrichedDate();
        if (latestEnriched == null) {
            throw new BizException(GuardianErrors.PARAM_INVALID,
                    "enriched 数据面缺失，无法确定基线时点（请先跑盘后管道）");
        }
        profiles.createBaseline(strategyId, "trailing_reference", objective, latestEnriched,
                new LinkedHashMap<>(), Map.of("kind", "manual_adopt"));
        var run = runExe.submit(userId, Map.of("strategy_ids", List.of(strategyId)),
                "manual", null);
        return Map.of("ok", true, "strategy_id", strategyId, "run_id", run.runId());
    }

    /** POST /guardian/{strategyId}/drop：放弃守护（只删档案不碰策略源码，:182-191）。 */
    @PostMapping("/guardian/{strategyId}/drop")
    public Map<String, Object> drop(@PathVariable String strategyId) {
        adminGate.requireAdmin();   // M107：drop 删的是全局共享档案
        if (!profiles.drop(strategyId)) {
            throw new BizException(GuardianErrors.PROFILE_NOT_FOUND,
                    "守护档案不存在: " + strategyId);
        }
        return Map.of("ok", true, "strategy_id", strategyId);
    }

    /** POST /guardian/{strategyId}/rerun：单策略复验（档案不存在 404，:194-202）。 */
    @PostMapping("/guardian/{strategyId}/rerun")
    public Map<String, Object> rerun(@PathVariable String strategyId) {
        adminGate.requireAdmin();   // M107：复验的是全局共享档案
        long userId = users.currentUserId();
        if (profiles.find(strategyId).isEmpty()) {
            throw new BizException(GuardianErrors.PROFILE_NOT_FOUND,
                    "守护档案不存在: " + strategyId);
        }
        var run = runExe.submit(userId, Map.of("strategy_ids", List.of(strategyId)),
                "manual", null);
        return Map.of("ok", true, "strategy_id", strategyId, "run_id", run.runId());
    }

    /** POST /guardian/run：全部档案复验（:205-210）。 */
    @PostMapping("/guardian/run")
    public Map<String, Object> runAll() {
        adminGate.requireAdmin();   // M107：全池复验（消耗全局回测预算）
        long userId = users.currentUserId();
        var run = runExe.submit(userId, Map.of(), "manual", null);
        return Map.of("ok", true, "run_id", run.runId());
    }

    // ── run 查询 / SSE ──

    /** GET /guardian/runs：本人 run 列表（limit 1..100 否则 400，:213-222）。 */
    @GetMapping("/guardian/runs")
    public Map<String, Object> runs(@RequestParam(required = false) Integer limit) {
        long userId = users.currentUserId();
        if (limit != null && (limit < 1 || limit > 100)) {
            throw new BizException(GuardianErrors.PARAM_INVALID, "limit 须在 1~100 之间");
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (GuardianRunIndexRepository.GuardianRunRow row
                : registry.recentByUser(userId, limit == null ? 20 : limit)) {
            items.add(projectRow(row));
        }
        return Map.of("items", items);
    }

    /** GET /guardian/runs/{runId}：run 详情（succeeded 族附 summary 全文，:225-234）。 */
    @GetMapping("/guardian/runs/{runId}")
    public Map<String, Object> runDetail(@PathVariable String runId) {
        long userId = users.currentUserId();
        Optional<GuardianRunRegistry.GuardianRun> live = registry.find(userId, runId);
        if (live.isPresent()) {
            return projectRun(live.get());
        }
        return registry.indexRow(userId, runId).map(this::projectRow)
                .orElseThrow(() -> new BizException(GuardianErrors.RUN_NOT_FOUND,
                        "守护 run 不存在"));
    }

    /** SSE 事件流：Last-Event-ID 续传 + 15s 心跳 + 终态收流（票02 事件面消费）。 */
    @GetMapping(value = "/guardian/runs/{runId}/events",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String runId,
                             @RequestHeader(value = "Last-Event-ID", required = false)
                             String lastEventId) {
        long userId = users.currentUserId();
        GuardianRunRegistry.GuardianRun run = registry.find(userId, runId)
                .orElseThrow(() -> new BizException(GuardianErrors.RUN_NOT_FOUND,
                        "守护 run 不存在"));
        long cursor = parseCursor(lastEventId);
        SseEmitter emitter = new SseEmitter(0L);
        pumpExecutor.execute(() -> SseBufferPump.pump(emitter, "guardian-sse-pump-",
                cursor, SSE_POLL_MILLIS, SSE_HEARTBEAT_MILLIS, guardianBuffer(run)));
        emitter.onTimeout(emitter::complete);
        emitter.onError(error -> emitter.completeWithError(error));
        return emitter;
    }

    // ── 组合建议 ──

    /** POST /guardian/combinations/scan：healthy 两两相关性扫描（票07 真做面）。 */
    @PostMapping("/guardian/combinations/scan")
    public Map<String, Object> scanCombinations() {
        adminGate.requireAdmin();   // M107：扫描结果落全局 combinations.json
        long userId = users.currentUserId();
        var run = runExe.submit(userId, Map.of("mode", "combinations"), "manual", null);
        return Map.of("ok", true, "run_id", run.runId());
    }

    /**
     * POST /guardian/combinations/create：按组合建议创建 composite 组合并入护
     * （票08 真做面；上游 api/guardian.py combinations/create 同构——响应
     * {ok, strategy_id, created}，fail-closed 建议对校验 → GUARDIAN-001 400）。
     */
    @PostMapping("/guardian/combinations/create")
    public Map<String, Object> createCombination(@RequestBody(required = false)
                                                 Map<String, Object> body) {
        adminGate.requireAdmin();   // M107：组合定义落全局 composite 目录
        for (String key : List.of("a", "b")) {
            Object v = body == null ? null : body.get(key);
            if (v == null || String.valueOf(v).isEmpty() || String.valueOf(v).length() > 120) {
                throw new BizException(GuardianErrors.PARAM_INVALID,
                        key + " 须为 1~120 字符的策略 id");
            }
        }
        return combinationExe.create(String.valueOf(body.get("a")),
                String.valueOf(body.get("b")));
    }

    // ── config ──

    /** GET /guardian/config：5 键全量（:291-293）。 */
    @GetMapping("/guardian/config")
    public Map<String, Object> config() {
        return config.current();
    }

    /** PATCH /guardian/config：局部合并 + 联动重置（:296-312；规则核在 app 层）。 */
    @PatchMapping("/guardian/config")
    public Map<String, Object> patchConfig(@RequestBody(required = false)
                                           Map<String, Object> body) {
        adminGate.requireAdmin();   // M107：五键是 SYSTEM 层全局单份
        return config.patch(body);
    }

    // ── lab report（票06：聚合只读，每段独立降级）──

    /**
     * GET /backtest/lab/report：实验室聚合视图（上游 api/lab.py:32-106 对偶）——
     * mining 最近 run + guardian 统计 + 组合建议 + mined_ 名额。不落库、实时
     * 统计；任一段失败降级为空统计不报错（上游 :44-47/:70-71 同语义）。
     */
    @GetMapping("/lab/report")
    public Map<String, Object> labReport() {
        long userId = users.currentUserId();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generated_at", Instant.now().toString());
        out.put("mining", miningSection(userId));
        out.put("guardian", guardianSection());
        out.put("slots", slotsSection());
        Map<String, Object> combinations = profiles.readCombinations();
        out.put("combinations", combinations == null ? Map.of() : Map.of(
                "generated_at", combinations.get("generated_at"),
                "suggestions", combinations.getOrDefault("suggestions", List.of())));
        return out;
    }

    // ── 投影 ──

    /** run 投影（内存面，_project_run :344-361）：progress = 最近一条 progress 事件。 */
    private Map<String, Object> projectRun(GuardianRunRegistry.GuardianRun run) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", run.runId());
        out.put("status", run.status());
        out.put("request", parseJson(run.requestJson()));
        out.put("created_at", iso(run.createdAt()));
        out.put("updated_at", iso(run.finishTimestamp() > 0
                ? run.finishTimestamp() : System.currentTimeMillis()));
        out.put("started_at", run.startedAt() > 0 ? iso(run.startedAt()) : null);
        out.put("finished_at", run.finishTimestamp() > 0 ? iso(run.finishTimestamp()) : null);
        out.put("error", run.error());
        out.put("progress", lastProgress(run).orElse(null));
        if (run.done() && run.summary() != null) {
            out.put("summary", parseJson(run.summary().toString()));
        }
        return out;
    }

    /** run 投影（PG 行面，重启兜底）。 */
    private Map<String, Object> projectRow(GuardianRunIndexRepository.GuardianRunRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", row.runId());
        out.put("status", row.status());
        out.put("request", parseJson(row.requestJson()));
        out.put("created_at", row.createdAt().toString());
        out.put("updated_at", row.updatedAt().toString());
        out.put("started_at", null);
        out.put("finished_at", null);
        out.put("error", null);
        out.put("progress", null);
        if (row.summaryJson() != null) {
            out.put("summary", parseJson(row.summaryJson()));
        }
        return out;
    }

    /**
     * 档案投影（_project_profile :82-108 逐键）：name = 策略引擎 meta 名（未注册
     * 策略 null）；baseline.score/n_trades/max_drawdown 来自基线 metrics（标定前
     * trailing 基线如实 null）；last_check = checks 末条（缺省 null）。
     */
    private Map<String, Object> projectProfile(Map<String, Object> profile) {
        String strategyId = String.valueOf(profile.get("strategy_id"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy_id", strategyId);
        out.put("name", strategyName(strategyId));
        out.put("status", profile.get("status"));
        out.put("status_reason", profile.get("status_reason"));
        out.put("status_since", profile.get("status_since"));
        Map<String, Object> baseline = new LinkedHashMap<>();
        Object rawBaseline = profile.get("baseline");
        if (rawBaseline instanceof Map<?, ?> b) {
            baseline.put("kind", b.get("kind"));
            baseline.put("data_as_of", b.get("data_as_of"));
            baseline.put("objective", b.get("objective"));
            Map<?, ?> metrics = b.get("metrics") instanceof Map<?, ?> m ? m : Map.of();
            baseline.put("score", metrics.get("score"));
            baseline.put("n_trades", metrics.get("n_trades"));
            baseline.put("max_drawdown", metrics.get("max_drawdown"));
        } else {
            baseline.put("kind", null);
            baseline.put("data_as_of", null);
            baseline.put("objective", null);
            baseline.put("score", null);
            baseline.put("n_trades", null);
            baseline.put("max_drawdown", null);
        }
        out.put("baseline", baseline);
        List<Map<String, Object>> checks = checksOf(profile);
        out.put("checks_count", checks.size());
        int consecutiveWatch = GuardianCheckPolicy.consecutiveWatch(checks);
        out.put("consecutive_watch", consecutiveWatch);
        out.put("alert", consecutiveWatch >= 2);
        out.put("last_check", checks.isEmpty() ? null : projectLastCheck(checks.getLast()));
        out.put("updated_at", profile.get("updated_at"));
        return out;
    }

    /** last_check 投影（_project_last_check :64-79 键集）。 */
    private Map<String, Object> projectLastCheck(Map<String, Object> check) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checked_at", check.get("checked_at"));
        out.put("verdict", check.get("verdict"));
        out.put("skipped", Boolean.TRUE.equals(check.get("skipped")));
        out.put("reason", check.get("reason"));
        out.put("error", check.get("error"));
        out.put("degradation_pct", check.get("degradation_pct"));
        out.put("objective", check.get("objective"));
        out.put("window_start", check.get("window_start"));
        out.put("window_end", check.get("window_end"));
        out.put("k", check.get("k"));
        out.put("reasons", check.getOrDefault("reasons", List.of()));
        return out;
    }

    /** active_run 投影（ACTIVE 最近一条；跨用户全局单飞面 :315-319）。 */
    private Optional<Map<String, Object>> activeRun(long userId) {
        List<GuardianRunRegistry.GuardianRun> active = registry.activeRuns().stream()
                .sorted(Comparator.comparingLong(
                        GuardianRunRegistry.GuardianRun::createdAt).reversed())
                .toList();
        if (!active.isEmpty()) {
            return Optional.of(projectRun(active.getFirst()));
        }
        // 重启后内存空：PG 未终态行兜底（progress 为 null——编排未在本进程发生）
        return registry.findAnyActive().map(row -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("run_id", row.runId());
            out.put("status", row.status());
            out.put("request", parseJson(row.requestJson()));
            out.put("created_at", row.createdAt().toString());
            out.put("updated_at", row.updatedAt().toString());
            out.put("started_at", null);
            out.put("finished_at", null);
            out.put("error", null);
            out.put("progress", null);
            return out;
        });
    }

    // ── lab report 段装配 ──

    private Map<String, Object> guardianSection() {
        Map<String, Object> section = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> items = profiles.listProfiles();
            section.put("profiles", items.size());
            Map<String, Integer> byStatus = new LinkedHashMap<>();
            for (String status : List.of("pending", "healthy", "watch", "retired")) {
                byStatus.put(status, 0);
            }
            int alerts = 0;
            for (Map<String, Object> profile : items) {
                String status = String.valueOf(profile.get("status"));
                byStatus.merge(status, 1, Integer::sum);
                if (GuardianCheckPolicy.consecutiveWatch(checksOf(profile)) >= 2) {
                    alerts++;
                }
            }
            section.put("by_status", byStatus);
            section.put("alerts", alerts);
            section.put("last_run", lastGuardianRun());
        } catch (Exception e) {
            return Map.of("profiles", 0, "by_status", Map.of(), "alerts", 0, "last_run", null);
        }
        return section;
    }

    private Map<String, Object> lastGuardianRun() {
        // 最近一条守护 run（PG 面，含终态——上游 guardian.last_run 同语义）
        var rows = registry.recentByUser(users.currentUserId(), 1);
        if (rows.isEmpty()) {
            return null;
        }
        var row = rows.getFirst();
        Map<String, Object> lastRun = new LinkedHashMap<>();
        lastRun.put("run_id", row.runId());
        lastRun.put("status", row.status());
        lastRun.put("created_at", row.createdAt().toString());
        lastRun.put("finished_at", null);   // PG 行面无起止时刻投影（重启兜底面）
        return lastRun;
    }

    private Map<String, Object> miningSection(long userId) {
        try {
            // 最近一条挖掘 run（本用户面；无 run → null——上游 list_runs(5)[0] 同语义）
            var rows = miningRuns.findByUser(userId, 0, 1);
            if (rows.isEmpty()) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("last_run", null);
                return empty;   // Map.of 不收 null 值
            }
            var row = rows.getFirst();
            Map<String, Object> summary = parseMap(row.summaryJson());
            Map<String, Object> lastRun = new LinkedHashMap<>();
            lastRun.put("run_id", row.runId());
            lastRun.put("status", row.status());
            lastRun.put("created_at", row.createdAt().toString());
            lastRun.put("finished_at", null);
            for (String key : List.of("algorithm_version", "confidence", "candidate_count",
                    "valid_fold_count", "trials_used")) {
                lastRun.put(key, summary.get(key));
            }
            lastRun.put("refinement", summary.get("refinement"));
            Map<String, Object> section = new LinkedHashMap<>();
            section.put("last_run", lastRun);
            return section;
        } catch (Exception e) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("last_run", null);
            return fallback;
        }
    }

    private Map<String, Object> slotsSection() {
        try {
            // 活跃 mined_ 策略数（strategies/custom 目录面——发布落点，票09 消费同口径）
            Path custom = Path.of(dataProperties.getDir(), "strategies", "custom");
            List<String> minedIds = new ArrayList<>();
            if (Files.isDirectory(custom)) {
                try (var stream = Files.list(custom)) {
                    for (String name : stream.map(p -> p.getFileName().toString()).toList()) {
                        if (name.startsWith("mined_") && name.endsWith(".py")) {
                            minedIds.add(name.substring(0, name.length() - 3));
                        }
                    }
                }
            }
            int limit = config.load().labMinedSlotLimit();
            Map<String, Object> slots = new LinkedHashMap<>();
            slots.put("active_mined", minedIds.size());
            slots.put("active_mined_ids", minedIds);
            slots.put("limit", limit);
            slots.put("full", limit > 0 && minedIds.size() >= limit);
            return slots;
        } catch (Exception e) {
            return Map.of("active_mined", 0, "active_mined_ids", List.of(),
                    "limit", 0, "full", false);
        }
    }

    // ── SSE 缓冲适配 ──

    private SseBufferPump.Buffer guardianBuffer(GuardianRunRegistry.GuardianRun run) {
        return new SseBufferPump.Buffer() {
            @Override
            public List<SseBufferPump.Frame> from(long cursor) {
                List<SseBufferPump.Frame> frames = new ArrayList<>();
                for (GuardianRunRegistry.RunEvent event : registry.eventsFrom(run, cursor)) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    JsonNode payload = event.payload();
                    if (payload != null && payload.isObject()) {
                        payload.fields().forEachRemaining(entry ->
                                data.put(entry.getKey(), jsonValue(entry.getValue())));
                    } else if (payload != null) {
                        data.put("value", payload.asText());
                    }
                    frames.add(new SseBufferPump.Frame(event.id(), event.name(), data));
                }
                return frames;
            }

            @Override
            public boolean terminal() {
                return run.done();
            }

            @Override
            public SseBufferPump.Frame terminalReplay() {
                Map<String, Object> payload = new HashMap<>();
                if (run.error() != null) {
                    payload.put("message", run.error());
                }
                return new SseBufferPump.Frame(0, run.terminalStatus(), payload);
            }

            @Override
            public boolean isTerminalName(String name) {
                return GuardianRunIndexRepository.isTerminal(name);
            }
        };
    }

    // ── 小工具 ──

    private void requireObjective(String objective) {
        if (!GuardianCheckPolicy.SUPPORTED_OBJECTIVES.contains(objective)) {
            throw new BizException(GuardianErrors.OBJECTIVE_UNSUPPORTED,
                    "objective 不在本部署支持集合: " + objective
                            + "（支持: " + GuardianCheckPolicy.SUPPORTED_OBJECTIVES + "）");
        }
    }

    private void requireStrategy(String strategyId) {
        // composite 组合同为可入护策略面（守护冠军组合创建即入护，允许 rerun 一致操作）
        if (strategyRegistry.find(strategyId).isEmpty()
                && compositeStore.find(strategyId).isEmpty()) {
            throw new BizException(GuardianErrors.PROFILE_NOT_FOUND,
                    "策略不存在: " + strategyId);
        }
    }

    private static String strategyName(String strategyId) {
        return StrategyRegistry.withBuiltinDefaults().find(strategyId)
                .map(BuiltinStrategy::name).orElse(null);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> checksOf(Map<String, Object> profile) {
        Object checks = profile.get("checks");
        return checks instanceof List<?> list
                ? (List<Map<String, Object>>) list : List.of();
    }

    private static Optional<Map<String, Object>> lastProgress(
            GuardianRunRegistry.GuardianRun run) {
        List<GuardianRunRegistry.RunEvent> events = run.eventHistory();
        for (int i = events.size() - 1; i >= 0; i--) {
            if (GuardianRunRegistry.GuardianRunEvents.PROGRESS.equals(events.get(i).name())
                    && events.get(i).payload().isObject()) {
                Map<String, Object> data = new LinkedHashMap<>();
                events.get(i).payload().fields().forEachRemaining(e ->
                        data.put(e.getKey(), jsonValue(e.getValue())));
                return Optional.of(data);
            }
        }
        return Optional.empty();
    }

    private static Object jsonValue(JsonNode node) {
        return switch (node.getNodeType()) {
            case STRING -> node.asText();
            case BOOLEAN -> node.asBoolean();
            case NUMBER -> node.isIntegralNumber() ? node.asLong() : node.asDouble();
            case NULL -> null;
            default -> node.toString();
        };
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null) {
            return Map.of();
        }
        try {
            return JSON.readValue(json,
                    new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** jsonb 文本 → 纯 Map/List（JsonNode 直放响应会被外层序列化成自省字段）。 */
    private Object parseJson(String json) {
        if (json == null) {
            return Map.of();
        }
        try {
            return JSON.readValue(json, Object.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String iso(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).toString();
    }

    private static long parseCursor(String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(lastEventId);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
