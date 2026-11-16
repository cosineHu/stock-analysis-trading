package com.cosine.stock;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.mining.MiningDataPlane;
import com.cosine.stock.app.mining.MiningQuotaService;
import com.cosine.stock.app.mining.MiningRunExe;
import com.cosine.stock.app.mining.MiningRunRegistry;
import com.cosine.stock.app.mining.MiningSidecarLauncher;
import com.cosine.stock.app.mining.MiningSidecarProperties;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M4.5 票03：Java 门房编排接缝测试（不经 HTTP——控制器归票04）。
 *
 * <p>桩 worker（{@code app.mining.worker-script} 注入；python 守卫
 * {@code assumeTrue}——CI 无 python 不红）：stdin 读信封至 EOF → 按
 * {@code payload.behavior} 分支（succeed/cancel/hang/sleep）出 progress + result
 * JSONL，退出码语义对齐票01 worker；信封与环境变量快照落盘供红线断言。断言面：
 * <ol>
 *   <li><b>Launcher 全生命周期</b>：spawn→事件流→succeeded；取消信号文件→协作退出
 *       cancelled（exit 0）；超时→destroy 兜底 failed；</li>
 *   <li><b>数据面供给</b>：信封 data_fingerprint 顶层三键（generation 来自
 *       .matrix_generation_stock.json marker；latest_enriched_date 来自分区枚举；
 *       app.mining.data-dir 缺省回退 app.data.dir）；payload.require_regime 固定
 *       false、指纹顶层固化不进 payload；</li>
 *   <li><b>环境白名单红线</b>：sidecar env 键集合 ⊆ 白名单（其余一律不传，密钥零
 *       进入——票01 审查 S2）；PYTHONUNBUFFERED=1；</li>
 *   <li><b>双写一致性</b>：PG mining_runs 终态/summary/artifact_paths 与内存态同步；</li>
 *   <li><b>Last-Event-ID 游标回放</b>：eventsFrom(0) 全量、eventsFrom(游标) 只回尾部；</li>
 *   <li><b>全局 Semaphore(1) 互斥</b>：双用户双 run 采样时间线，无并行 running 窗口
 *       （第二个等待，第一个完成后进入）；</li>
 *   <li><b>配额与去重</b>：quota.mining.daily 默认 5（V21 config_definitions 注册、
 *       配置链即时解析）/超限 MINING-QUOTA（429 码）；单用户并发 1；签名去重
 *       MINING-DUP 且先于配额闸、force 绕行去重落到配额、终态不占用签名面、
 *       跨用户不占用。</li>
 * </ol>
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MiningSidecarOrchestrationTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final String PYTHON = System.getProperty("mining.python",
            System.getenv().getOrDefault("MINING_PYTHON", "python"));

    /** 票01 边界测试同款环境白名单（红线断言的参照集；LC_CTYPE 为 JDK Linux
     *  ProcessBuilder 注入面——env.clear() 后仍出现，CI run#60 实证）。 */
    static final Set<String> ENV_WHITELIST = Set.of(
            "PATH", "PYTHONUNBUFFERED", "SYSTEMROOT", "SYSTEMDRIVE", "COMSPEC",
            "TEMP", "TMP", "APPDATA", "PYTHONPATH",
            "PROCESSOR_IDENTIFIER", "PROCESSOR_ARCHITECTURE",
            "NUMBER_OF_PROCESSORS", "OS", "LC_CTYPE");

    /** 225 个 2025-01-06 起的 weekdays 的最后一天（seedEnrichedMinimal 分区尾）。 */
    static final String LATEST_DATE = "2025-11-14";

    static final long USER_SUCCEED = 9101;
    static final long USER_CANCEL = 9102;
    static final long USER_MUTEX_A = 9103;
    static final long USER_MUTEX_B = 9104;
    static final long USER_DUP = 9106;
    static final long USER_DUP_OTHER = 9107;

    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void seedFixtureUsers() {
        // V38 外键级联（补记·三十三）：合成 user_id 需真实 users 行。
        // 9108/9109/9110/9112 是各用例内联用量（提交/配额/白名单），与上方
        // 常量用户一样必须预置——4eabf84b0d 首轮漏种实证（quotaDaily…
        // 与 sidecarEnvironment… 两用例 FK 红）。
        for (long id : new long[]{USER_SUCCEED, USER_CANCEL, USER_MUTEX_A, USER_MUTEX_B,
                                  USER_DUP, USER_DUP_OTHER, 9108, 9109, 9110, 9112}) {
            jdbc.update("INSERT INTO users (id, username, password_hash) VALUES (?, ?, 'fixture') ON CONFLICT DO NOTHING", id, "fixture-" + id);
        }
    }

    static final Path dataDir = createTempDir("mining-orch-data");
    static final Path stubScript = writeStub(createTempDir("mining-orch-stub"));

    static final AtomicReference<String> mutexA = new AtomicReference<>();
    static final AtomicReference<String> mutexB = new AtomicReference<>();

    static String generation;

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.mining.worker-script", () -> stubScript.toString());
        // app.mining.data-dir 留空——「缺省回退 app.data.dir」数据面路径在此覆盖
    }

    @Autowired
    MiningRunExe runs;
    @Autowired
    MiningRunRegistry registry;
    @Autowired
    MiningSidecarLauncher launcher;
    @Autowired
    MiningDataPlane dataPlane;
    @Autowired
    MiningQuotaService quota;
    @Autowired
    MiningRunIndexRepository indexRepository;
    @Autowired
    UserConfigValueRepository userConfigValues;

    @BeforeAll
    static void seedDataDir() {
        Assumptions.assumeTrue(pythonAvailable(),
                "python 不可用（门房编排测试跳过，CI 无 python 不红）");
        generation = UUID.randomUUID().toString().replace("-", "");
        writeMarker();
        seedEnrichedMinimal();
        for (String sub : List.of("user_data/strategies", "strategies/custom",
                "strategies/ai", "strategies/composite")) {
            uncheckedCreateDirectories(dataDir.resolve(sub));
        }
    }

    // ───────────────────────── AC: spawn→事件流→succeeded + 数据面 + 双写 + 回放

    @Test
    @Timeout(180)
    void submitRunsFullLifecycleWithDualWriteFingerprintAndReplay() throws Exception {
        String runId = runs.submit(USER_SUCCEED, request("succeed"), "manual", false);

        MiningRunRegistry.MiningRun run = awaitDone(runId, USER_SUCCEED, 120);
        assertThat(run.status()).as("成功终态").isEqualTo("succeeded");

        // 事件历史：queued → running → progress* → 终态（SSE 回放面）
        List<MiningRunRegistry.RunEvent> history = run.eventHistory();
        assertThat(history.get(0).name()).as("首事件 queued").isEqualTo("queued");
        assertThat(history).extracting(MiningRunRegistry.RunEvent::name)
                .contains("running", "progress");
        assertThat(history.get(history.size() - 1).name())
                .as("末事件=终态").isEqualTo("succeeded");

        // Last-Event-ID 游标回放：0 = 全量；游标 = 尾部（断线续传语义）
        long cursor = history.get(history.size() - 2).id();
        assertThat(registry.eventsFrom(run, 0)).as("游标 0 全量回放").hasSize(history.size());
        assertThat(registry.eventsFrom(run, cursor))
                .as("游标后续传只回尾部")
                .containsExactly(history.get(history.size() - 1));

        // PG 双写：终态/summary/artifact_paths 与内存态同步
        Optional<MiningRunIndexRepository.MiningRunRow> row =
                indexRepository.findByUserAndRun(USER_SUCCEED, runId);
        assertThat(row).as("PG 索引行存在").isPresent();
        assertThat(row.orElseThrow().status()).as("PG 终态同步").isEqualTo("succeeded");
        JsonNode summary = JSON.readTree(row.orElseThrow().summaryJson());
        assertThat(summary.get("status").asText()).isEqualTo("succeeded");
        assertThat(summary.get("candidate_count").asInt()).as("summary 候选数").isEqualTo(2);
        JsonNode artifactPaths = JSON.readTree(row.orElseThrow().artifactPathsJson());
        assertThat(artifactPaths).hasSize(4);
        artifactPaths.forEach(path -> {
            assertThat(path.asText()).endsWith(".parquet");
            assertThat(path.asText()).contains(runId);
        });

        // 配额句柄已回吐：并发计数归零、日配额已计 1（默认 5 = V21 注册口径）
        assertThat(quota.snapshot(USER_SUCCEED))
                .containsEntry("running", 0)
                .containsEntry("used_today", 1L)
                .containsEntry("daily_limit", 5);

        // 数据面供给：信封顶层 data_fingerprint 三键 + require_regime 固定 false
        JsonNode envelope = JSON.readTree(
                Files.readString(dataDir.resolve("_sidecar_envelope_" + runId + ".json")));
        assertThat(envelope.get("run_id").asText()).isEqualTo(runId);
        assertThat(envelope.get("data_dir").asText())
                .as("app.mining.data-dir 缺省回退 app.data.dir")
                .isEqualTo(dataDir.toAbsolutePath().toString());
        JsonNode fingerprint = envelope.get("data_fingerprint");
        assertThat(fingerprint.get("asset_type").asText()).isEqualTo("stock");
        assertThat(fingerprint.get("generation").asText())
                .as("generation 来自 enriched marker").isEqualTo(generation);
        assertThat(fingerprint.get("latest_enriched_date").asText())
                .as("latest_enriched_date 来自分区枚举").isEqualTo(LATEST_DATE);
        assertThat(envelope.get("payload").get("require_regime").asBoolean())
                .as("require_regime 固定 false").isFalse();
        assertThat(envelope.get("payload").has("data_fingerprint"))
                .as("指纹顶层固化，不进 payload").isFalse();
        assertThat(registry.eventsFrom(run, history.get(history.size() - 1).id()))
                .as("终态游标后无新增事件").isEmpty();
    }

    @Test
    @Timeout(120)
    void sidecarEnvironmentIsWhitelisted() throws Exception {
        // 桩把 os.environ 快照落盘：键集合 ⊆ 白名单（密钥零进入红线）
        String runId = runs.submit(9108, request("succeed"), "manual", false);
        awaitDone(runId, 9108, 120);

        JsonNode envDump = JSON.readTree(Files.readString(
                dataDir.resolve("_sidecar_env_" + runId + ".json")));
        List<String> keys = new ArrayList<>();
        envDump.fieldNames().forEachRemaining(keys::add);
        List<String> whitelistLower = ENV_WHITELIST.stream()
                .map(key -> key.toLowerCase(Locale.ROOT)).toList();
        assertThat(keys)
                .as("sidecar 环境白名单红线：子进程 env 键 ⊆ 白名单（大小写不敏感）")
                .allSatisfy(key -> assertThat(whitelistLower)
                        .contains(key.toLowerCase(Locale.ROOT)));
        assertThat(envDump.path("PYTHONUNBUFFERED").asText())
                .as("行缓冲强制 1").isEqualTo("1");
        assertThat(envDump.hasNonNull("PATH")).as("PATH 必传（解释器解析）").isTrue();
    }

    @Test
    @Timeout(120)
    void cancelFileTriggersCooperativeExitWithTerminalCancelled() throws Exception {
        String runId = runs.submit(USER_CANCEL, request("cancel"), "manual", false);
        awaitStatus(runId, USER_CANCEL, "running", 60);

        assertThat(runs.cancel(USER_CANCEL, runId)).as("取消信号已写").isTrue();
        MiningRunRegistry.MiningRun run = awaitDone(runId, USER_CANCEL, 60);
        assertThat(run.status()).as("协作取消终态").isEqualTo("cancelled");
        assertThat(run.process().exitValue()).as("协作取消退出码 0").isZero();

        Optional<MiningRunIndexRepository.MiningRunRow> row =
                indexRepository.findByUserAndRun(USER_CANCEL, runId);
        assertThat(row.orElseThrow().status()).as("PG 终态同步 cancelled").isEqualTo("cancelled");

        // 取消幂等/隔离：终态再取消 → false；跨用户 → false（不泄露存在性）
        assertThat(runs.cancel(USER_CANCEL, runId)).as("终态 run 不可再取消").isFalse();
        assertThat(runs.cancel(USER_MUTEX_A, runId)).as("跨用户取消拒绝").isFalse();
    }

    @Test
    @Timeout(120)
    void timeoutDestroysSidecarProcessIntoFailedTerminal() throws Exception {
        // 独立门房实例（短超时 600ms；bean 门房保持 30 分钟默认不受影响）
        MiningSidecarProperties timeoutProps = new MiningSidecarProperties();
        timeoutProps.setWorkerScript(stubScript.toString());
        timeoutProps.setRunTimeoutMinutes(Duration.ofMillis(600));
        MiningSidecarLauncher timeoutLauncher =
                new MiningSidecarLauncher(timeoutProps, dataPlane, registry);

        String runId = "orch-timeout-" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 8);
        Map<String, Object> request = request("hang");
        MiningRunRegistry.MiningRun run = registry.register(USER_MUTEX_A, runId, "manual",
                MiningRunExe.signature(request),
                JSON.writeValueAsString(request),
                dataDir.resolve(runId + ".cancel"));
        timeoutLauncher.launch(run, request, null);

        run = awaitDone(runId, USER_MUTEX_A, 60);
        assertThat(run.status()).as("超时 → failed 终态").isEqualTo("failed");
        assertThat(run.process().isAlive()).as("sidecar 进程已被 destroy").isFalse();
        assertThat(run.summary().get("error").asText()).contains("超时");

        Optional<MiningRunIndexRepository.MiningRunRow> row =
                indexRepository.findByUserAndRun(USER_MUTEX_A, runId);
        assertThat(row.orElseThrow().status()).as("PG 终态同步 failed").isEqualTo("failed");
    }

    // ─────────────────────────────────────────────── AC: 全局 Semaphore(1) 互斥

    @Test
    @Timeout(180)
    void globalSemaphoreSerializesRunsAcrossUsers() throws Exception {
        List<String> overlapping = new CopyOnWriteArrayList<>();
        AtomicBoolean watching = new AtomicBoolean(true);
        Thread watcher = new Thread(() -> {
            while (watching.get()) {
                Optional<MiningRunRegistry.MiningRun> a = mutexA.get() == null
                        ? Optional.empty() : registry.find(USER_MUTEX_A, mutexA.get());
                Optional<MiningRunRegistry.MiningRun> b = mutexB.get() == null
                        ? Optional.empty() : registry.find(USER_MUTEX_B, mutexB.get());
                if (a.isPresent() && b.isPresent()
                        && "running".equals(a.get().status())
                        && "running".equals(b.get().status())) {
                    overlapping.add("concurrent-running");
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        watcher.setDaemon(true);
        watcher.start();
        try {
            String idA = runs.submit(USER_MUTEX_A, request("sleep"), "manual", false);
            String idB = runs.submit(USER_MUTEX_B, request("sleep"), "manual", false);
            mutexA.set(idA);
            mutexB.set(idB);
            awaitDone(idA, USER_MUTEX_A, 120);
            awaitDone(idB, USER_MUTEX_B, 120);
        } finally {
            watching.set(false);
            watcher.join(2000);
        }
        assertThat(overlapping)
                .as("全局并发 1：任一时刻至多一个 run 处于 running（第二个等待）")
                .isEmpty();
    }

    // ─────────────────────────────────────────────── AC: 配额与签名去重

    @Test
    @Timeout(60)
    void quotaDailyDefaultConcurrencyAndConfigChain() {
        // 日配额默认 5（V21 config_definitions 注册，配置链解析）
        assertThat(quota.dailyLimit(USER_DUP_OTHER)).as("quota.mining.daily 默认 5").isEqualTo(5);

        // 连续 acquire→release ×5 成功，第 6 次 → 429 码 MINING-QUOTA
        // （独立用户 9112：release 只回吐并发槽不回吐日配额——不复用
        // USER_DUP_OTHER，防 submitPath 的跨用户域撞残余 5/5）
        for (int i = 0; i < 5; i++) {
            quota.acquire(9112).release();
        }
        assertThatThrownBy(() -> quota.acquire(9112))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("挖掘日配额已用尽")
                .extracting("errCode")
                .isEqualTo(MiningErrors.QUOTA_EXCEEDED);

        // 单用户并发 1：占位不释放 → 第二次 acquire 429（并发上限文案）
        MiningQuotaService.ReleaseHandle held = quota.acquire(9109);
        assertThatThrownBy(() -> quota.acquire(9109))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("并发挖掘任务已达上限")
                .extracting("errCode")
                .isEqualTo(MiningErrors.QUOTA_EXCEEDED);
        held.release();

        // 配置链：用户覆盖值即时生效（改即生效语义）
        userConfigValues.upsert(9110, "quota.mining.daily", "2");
        assertThat(quota.dailyLimit(9110)).as("用户覆盖 2 即时生效").isEqualTo(2);
    }

    @Test
    @Timeout(180)
    void submitPathEnforcesQuotaAndSignatureDedup() throws Exception {
        // 活跃 run 占住并发槽（cancel 分支驻留至收到取消信号）；finally 兜底取消——
        // 任一断言失败也必须释放全局 Semaphore 槽，否则毒化同类后续测试（CI run#58 教训）
        String active = runs.submit(USER_DUP, request("cancel"), "manual", false);
        try {
            // 同参同用户重复提交 → 400 MINING-DUP（签名去重先于配额闸）
            assertThatThrownBy(() -> runs.submit(USER_DUP, request("cancel"), "manual", false))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("同参数挖掘任务进行中")
                    .extracting("errCode")
                    .isEqualTo(MiningErrors.SIGNATURE_ACTIVE);

            // force 绕过签名去重 → 落到配额并发闸（MINING-QUOTA）——两闸次序证据
            assertThatThrownBy(() -> runs.submit(USER_DUP, request("cancel"), "manual", true))
                    .isInstanceOf(BizException.class)
                    .extracting("errCode")
                    .isEqualTo(MiningErrors.QUOTA_EXCEEDED);

            // 活跃 run 先收尾（释放全局 Semaphore 槽——后续 submit 才能拿到槽执行；
            // CI run#60 教训：active 占槽期间跨用户 run 永远 queued）
            runs.cancel(USER_DUP, active);
            awaitDone(active, USER_DUP, 60);

            // 跨用户同参不占用（per-user 去重域）
            String other = runs.submit(USER_DUP_OTHER, request("cancel"), "manual", false);
            runs.cancel(USER_DUP_OTHER, other);
            awaitDone(other, USER_DUP_OTHER, 60);

            // 终态不占用签名面：同参再提交放行
            String resubmit = runs.submit(USER_DUP, request("cancel"), "manual", false);
            runs.cancel(USER_DUP, resubmit);
            awaitDone(resubmit, USER_DUP, 60);
        } finally {
            runs.cancel(USER_DUP, active);
            awaitDone(active, USER_DUP, 60);
        }
    }

    // ─────────────────────────────────────────────── helpers

    static Map<String, Object> request(String behavior) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("factor_names", List.of("momentum_20d"));
        request.put("strategy_ids", List.of("ma_golden_cross"));
        request.put("symbols", List.of("600001.SH"));
        // balanced 需 786 bar、夹具 225 → 提交预检（require_mining_availability
        // 同款）会 400 拒绝，桩测一律走 exploratory
        request.put("budget_profile", "exploratory");
        request.put("behavior", behavior);
        return request;
    }

    MiningRunRegistry.MiningRun awaitDone(String runId, long userId, long seconds)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + seconds * 1000;
        while (System.currentTimeMillis() < deadline) {
            Optional<MiningRunRegistry.MiningRun> run = registry.find(userId, runId);
            if (run.isPresent() && run.get().done()) {
                return run.get();
            }
            TimeUnit.MILLISECONDS.sleep(50);
        }
        throw new AssertionError("run " + runId + " 未在 " + seconds + "s 内终态");
    }

    void awaitStatus(String runId, long userId, String expected, long seconds)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + seconds * 1000;
        while (System.currentTimeMillis() < deadline) {
            Optional<MiningRunRegistry.MiningRun> run = registry.find(userId, runId);
            if (run.isPresent() && expected.equals(run.get().status())) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
        throw new AssertionError("run " + runId + " 未在 " + seconds + "s 内进入 " + expected);
    }

    // ─────────────────────────────────────────────── 合成数据面 + 桩 worker

    static void writeMarker() {
        try {
            Map<String, Object> marker = Map.of(
                    "state", "ready",
                    "generation", generation,
                    "updated_at_ns", System.nanoTime());
            Files.writeString(dataDir.resolve(".matrix_generation_stock.json"),
                    JSON.writeValueAsString(marker), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 225 分区（exploratory 单折 219 bar 提交预检过关；桩 run 不消费数据内容）。 */
    static void seedEnrichedMinimal() {
        ParquetEnrichedRepository repository =
                new ParquetEnrichedRepository(dataDir.toAbsolutePath().toString());
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = LocalDate.of(2025, 1, 6);
        while (days.size() < 225) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        List<EnrichedRow> rows = new ArrayList<>();
        for (LocalDate d : days) {
            KlineRow raw = new KlineRow("600001.SH", d,
                    9.9, 10.1, 9.8, 10.0, 1_000_000.0, 5e8);
            rows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(0, 0))
                    .turnoverRate(1.5)
                    .build());
        }
        repository.upsert(rows);
    }

    static Path createTempDir(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void uncheckedCreateDirectories(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 桩 worker（协议面与票01 worker 同形：stdin 读至 EOF → JSONL 逐行 → result
     * 末行；行为由 payload.behavior 分支）。信封与环境键快照落盘供测试断言。
     */
    static Path writeStub(Path dir) {
        try {
            Files.createDirectories(dir);
            Path script = dir.resolve("stub_worker.py");
            Files.writeString(script, """
                import json, os, sys, time
                from pathlib import Path

                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()

                def main():
                    raw = sys.stdin.read()          # 读至 EOF：门房写完必须关 stdin
                    env = json.loads(raw)
                    run_id = env["run_id"]
                    cancel_file = Path(env["cancel_file"])
                    data_dir = Path(env["data_dir"])
                    (data_dir / ("_sidecar_envelope_" + run_id + ".json")).write_text(
                        raw, encoding="utf-8")
                    (data_dir / ("_sidecar_env_" + run_id + ".json")).write_text(
                        json.dumps(dict(os.environ)), encoding="utf-8")
                    req = env["payload"]
                    behavior = req.get("behavior", "succeed")

                    emit({"type": "progress", "payload": {"phase": "panel", "done": 0, "total": 1}})
                    if behavior == "cancel":
                        while not cancel_file.exists():
                            time.sleep(0.05)
                        emit({"type": "progress", "payload": {"phase": "cancel_seen"}})
                        emit({"type": "result", "payload": {"status": "cancelled", "elapsed_ms": 1.0}})
                        sys.exit(0)
                    if behavior == "hang":
                        deadline = time.time() + 120
                        while time.time() < deadline and not cancel_file.exists():
                            time.sleep(0.05)
                        emit({"type": "result", "payload": {"status": "succeeded"}})
                        sys.exit(0)
                    if behavior == "sleep":
                        time.sleep(1.2)
                    emit({"type": "progress", "payload": {"phase": "search", "done": 1, "total": 1}})
                    emit({"type": "result", "payload": {
                        "status": "succeeded", "candidate_count": 2,
                        "artifacts": ["factors", "correlation", "candidates", "folds"],
                        "peak_rss_bytes": 123456789}})
                    sys.exit(0)

                main()
                """, StandardCharsets.UTF_8);
            return script;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean pythonAvailable() {
        try {
            Process p = new ProcessBuilder(PYTHON, "--version")
                    .redirectErrorStream(true).start();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
