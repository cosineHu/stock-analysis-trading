package com.cosine.stock;

import com.cosine.stock.app.mining.MiningRunExe;
import com.cosine.stock.app.mining.MiningRunRegistry;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository;
import com.cosine.stock.testsupport.MiningStrategySeed;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.io.LocalOutputFile;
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

/**
 * M4.5 票03 AC：「同指纹双跑一致性对拍」——<b>编排层零语义漂移</b>证据
 * （python 守卫 assumeTrue，CI 无 python 不红；本机留证日志）。
 *
 * <p>同一合成 DATA_DIR（票01 边界测试先例：2 标的 × 225 交易日 enriched 分区 +
 * generation marker + instruments + 空自定义族目录）、同参数：
 * <ol>
 *   <li>(a) <b>Java 门房编排</b>：MiningRunExe.submit → Launcher spawn 真实
 *       mining_worker.py（env 白名单/信封协议走生产同一条链路）；</li>
 *   <li>(b) <b>直接 python 直跑</b>：ProcessBuilder 不经 Launcher（票01 边界测试
 *       同款 spawn）。</li>
 * </ol>
 *
 * <p><b>双 run_id 裁决</b>：(a)(b) 用不同 run_id、<b>共用同一 DATA_DIR</b>——
 * TSP RunStore 按 run_id 分目录（worker ensure_manifest 以 run_id 预登记），
 * run_mining_runtime 无 run 级签名幂等跳过（勘察：candidate_signature 是候选级
 * 概念，与 run 无关），无需双份数据面；两 run 各自落盘 artifacts 独立可比。
 *
 * <p>断言面（不逐值——时间戳/RSS/字节量除外项）：终态一致 + 候选数一致 +
 * artifact 键集合一致（result.artifacts 与 manifest.artifacts 双面）。
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MiningSidecarDualRunConsistencyTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final String PYTHON = System.getProperty("mining.python",
            System.getenv().getOrDefault("MINING_PYTHON", "python"));

    /** exploratory 1 外层 fold 最少 219 bar（126+30+63），留 6 日余量（票01 同值）。 */
    static final int TRADING_DAYS = 225;
    static final List<String> SYMBOLS = List.of("600001.SH", "000002.SZ");
    static final long USER = 9201;

    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void seedFixtureUsers() {
        // V38 外键级联（补记·三十三）：合成 user_id 需真实 users 行
        jdbc.update("INSERT INTO users (id, username, password_hash) VALUES (?, ?, 'fixture') ON CONFLICT DO NOTHING", USER, "fixture-9201");
    }

    static final Path dataDir = createTempDir("mining-dualrun-data");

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
        // app.mining.worker-script 留空——编排 (a) 走仓库真实 mining_worker.py（生产同源）
    }

    @Autowired
    MiningRunExe runs;
    @Autowired
    MiningRunRegistry registry;
    @Autowired
    MiningRunIndexRepository indexRepository;

    @BeforeAll
    static void seedDataDir() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(),
                "python 不可用（双跑一致性对拍跳过，CI 无 python 不红）");
        generation = UUID.randomUUID().toString().replace("-", "");
        seedEnriched();
        seedInstruments();
        MiningStrategySeed.seedGoldenCross(dataDir);
        writeMarker();
        for (String sub : List.of("user_data/strategies", "strategies/custom",
                "strategies/ai", "strategies/composite")) {
            Files.createDirectories(dataDir.resolve(sub));
        }
    }

    @Test
    @Timeout(900)
    void orchestratedRunMatchesDirectRunOnTerminalCandidatesAndArtifacts() throws Exception {
        // ── (a) Java 门房编排（真 worker，生产同一条链路：白名单 env/信封/读线程）
        String runIdA = runs.submit(USER, miningRequest(), "manual", false);
        MiningRunRegistry.MiningRun runA = awaitDone(runIdA, 600);
        logSettled("(a) Java 编排", runIdA, runA.status());

        // ── (b) 直接 python 直跑（不经 Launcher；票01 边界测试同款 spawn）
        String runIdB = "dualrun-direct-" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 8);
        DirectRun direct = spawnDirect(runIdB);
        awaitExit(direct, 600);
        logSettled("(b) python 直跑", runIdB,
                direct.terminal().get("payload").get("status").asText());

        // ── 三面一致性
        JsonNode resultA = runA.summary();
        JsonNode resultB = direct.terminal().get("payload");

        // ① 终态一致
        String statusA = resultA.get("status").asText();
        String statusB = resultB.get("status").asText();
        assertThat(statusA).as("终态一致 (a=%s, b=%s)".formatted(statusA, statusB)).isEqualTo(statusB);
        assertThat(statusA).as("冒烟窗终态成功族").isIn("succeeded", "succeeded_with_budget_exhausted");

        // ② 候选数一致（不逐值：时间戳/RSS/字节量/耗时类不比）
        assertThat(resultA.get("candidate_count").asInt())
                .as("候选数一致").isEqualTo(resultB.get("candidate_count").asInt());
        assertThat(resultA.get("factor_count").asInt())
                .as("因子数一致").isEqualTo(resultB.get("factor_count").asInt());
        assertThat(resultA.get("valid_fold_count").asInt())
                .as("有效折数一致").isEqualTo(resultB.get("valid_fold_count").asInt());

        // ③ artifact 键集合一致（result.artifacts + manifest.artifacts 双面）
        assertThat(artifactKeysFromResult(resultA))
                .as("(a) result artifact 键").isNotEmpty();
        assertThat(artifactKeysFromResult(resultA))
                .as("artifact 键集合一致（result 面）")
                .containsExactlyElementsOf(artifactKeysFromResult(resultB));
        assertThat(artifactKeysFromManifest(runIdA))
                .as("artifact 键集合一致（manifest 面）")
                .containsExactlyElementsOf(artifactKeysFromManifest(runIdB));

        // 双写留证：编排 run 的 PG 索引行终态与 summary 一致（02 仓库在编排下复验）
        Optional<MiningRunIndexRepository.MiningRunRow>
                row = indexRepository.findByUserAndRun(USER, runIdA);
        assertThat(row).as("(a) PG 索引行存在").isPresent();
        assertThat(row.orElseThrow().status()).as("(a) PG 终态=内存终态").isEqualTo(statusA);
        assertThat(registry.find(USER, runIdA).orElseThrow().eventHistory())
                .as("(a) 事件历史含 progress（编排链路事件流）")
                .anySatisfy(event -> assertThat(event.name()).isEqualTo("progress"));

        System.out.printf(
                "[dual-run] 对拍一致：status=%s candidate_count=%d artifact_keys=%s (runA=%s runB=%s)%n",
                statusA, resultA.get("candidate_count").asInt(),
                artifactKeysFromResult(resultA), runIdA, runIdB);
    }

    // ─────────────────────────────────────────────── (b) 直接直跑 spawn

    /** spawn 直跑 worker：stdin 喂信封 + stdout 逐行收集（票01 同款；env 白名单同单）。 */
    record DirectRun(Process process, List<String> stdoutLines, Thread reader) {

        JsonNode terminal() {
            List<String> lines = snapshot();
            assertThat(lines).as("(b) stdout 事件行非空").isNotEmpty();
            try {
                return JSON.readTree(lines.get(lines.size() - 1));
            } catch (IOException e) {
                throw new AssertionError("(b) 末行不可解析: "
                        + lines.get(lines.size() - 1), e);
            }
        }

        List<String> snapshot() {
            synchronized (stdoutLines) {
                return new ArrayList<>(stdoutLines);
            }
        }

        void awaitDrain() throws InterruptedException {
            reader.join(5000);
        }
    }

    DirectRun spawnDirect(String runId) throws IOException {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("run_id", runId);
        envelope.put("data_dir", dataDir.toAbsolutePath().toString());
        envelope.put("cancel_file", dataDir.resolve(runId + ".cancel")
                .toAbsolutePath().toString());
        envelope.put("data_fingerprint", Map.of(
                "asset_type", "stock",
                "generation", generation,
                "latest_enriched_date", ""));
        // require_regime 恒定 false 与编排 launcher 同值（mining_runtime.py 缺省
        // True 会尝试 regime 数据面——本仓无，直跑即崩，CI run#58 教训）
        Map<String, Object> payload = new LinkedHashMap<>(miningRequest());
        payload.put("require_regime", false);
        envelope.put("payload", payload);
        ProcessBuilder pb = new ProcessBuilder(PYTHON, workerScript().toAbsolutePath().toString());
        Map<String, String> env = pb.environment();
        env.clear();
        for (String key : new String[] {"PATH", "PYTHONUNBUFFERED", "SYSTEMROOT",
                "SYSTEMDRIVE", "COMSPEC", "TEMP", "TMP", "APPDATA", "PYTHONPATH",
                "PROCESSOR_IDENTIFIER", "PROCESSOR_ARCHITECTURE",
                "NUMBER_OF_PROCESSORS", "OS"}) {
            String value = System.getenv(key);
            if (value != null) {
                env.put(key, value);
            }
        }
        env.put("PYTHONUNBUFFERED", "1");
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process process = pb.start();
        List<String> lines = new ArrayList<>();
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream();
                 BufferedReader r = new BufferedReader(
                         new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (lines) {
                        lines.add(line);
                    }
                }
            } catch (IOException ignored) {
                // 进程退出：读线程结束
            }
        }, "dualrun-direct-stdout");
        reader.setDaemon(true);
        reader.start();
        try (var stdin = process.getOutputStream()) {
            stdin.write(JSON.writeValueAsBytes(envelope));
            stdin.write('\n');
            stdin.flush();
        }
        return new DirectRun(process, lines, reader);
    }

    static void awaitExit(DirectRun run, long timeoutSeconds) throws InterruptedException {
        if (!run.process().waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            run.process().destroyForcibly();
            throw new AssertionError("(b) 直跑 worker 未在窗口内退出; stdout=" + run.snapshot());
        }
        run.awaitDrain();
    }

    static Path workerScript() {
        for (Path dir = Paths.get("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("scripts").resolve("sidecar")
                    .resolve("mining_worker.py");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("scripts/sidecar/mining_worker.py 不在仓库内（cwd 错误）");
    }

    static Map<String, Object> miningRequest() {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("factor_names", List.of("momentum_20d"));
        request.put("strategy_ids", List.of("ma_golden_cross"));
        request.put("symbols", SYMBOLS);
        request.put("asset_type", "stock");
        request.put("budget_profile", "exploratory");
        request.put("forward_horizon", 5);
        request.put("max_combination_factors", 1);
        request.put("beam_width", 2);
        request.put("max_finalists", 2);
        return request;
    }

    static TreeSet<String> artifactKeysFromResult(JsonNode result) {
        TreeSet<String> keys = new TreeSet<>();
        result.path("artifacts").forEach(name -> keys.add(name.asText()));
        return keys;
    }

    TreeSet<String> artifactKeysFromManifest(String runId) throws IOException {
        Path manifest = dataDir.resolve("research").resolve("mining").resolve("runs")
                .resolve(runId).resolve("manifest.json");
        JsonNode node = JSON.readTree(Files.readString(manifest));
        TreeSet<String> keys = new TreeSet<>();
        node.path("artifacts").fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    MiningRunRegistry.MiningRun awaitDone(String runId, long seconds) throws InterruptedException {
        long deadline = System.currentTimeMillis() + seconds * 1000;
        while (System.currentTimeMillis() < deadline) {
            Optional<MiningRunRegistry.MiningRun> run = registry.find(USER, runId);
            if (run.isPresent() && run.get().done()) {
                return run.get();
            }
            TimeUnit.MILLISECONDS.sleep(200);
        }
        throw new AssertionError("编排 run " + runId + " 未在 " + seconds + "s 内终态");
    }

    static void logSettled(String label, String runId, String status) {
        System.out.printf("[dual-run] %s run_id=%s 终态=%s%n", label, runId, status);
    }

    // ─────────────────────────────────────────────── 合成 DATA_DIR（票01 同款）

    static List<LocalDate> tradingDays(LocalDate from, int count) {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = from;
        while (days.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    static double closeAt(int dayIndex, int symbolIndex) {
        double wave = 1.0 + 0.18 * Math.sin(dayIndex / 5.0 + symbolIndex * 1.7)
                + 0.08 * Math.sin(dayIndex / 2.1 + symbolIndex);
        return (10.0 + symbolIndex * 3.0 + dayIndex * 0.01) * wave;
    }

    static void seedEnriched() {
        ParquetEnrichedRepository repository =
                new ParquetEnrichedRepository(dataDir.toAbsolutePath().toString());
        List<LocalDate> days = tradingDays(LocalDate.of(2025, 1, 6), TRADING_DAYS);
        List<EnrichedRow> batch = new ArrayList<>();
        for (int i = 0; i < days.size(); i++) {
            for (int si = 0; si < SYMBOLS.size(); si++) {
                String symbol = SYMBOLS.get(si);
                double close = closeAt(i, si);
                double volume = (1_000_000.0 + i * 1000.0) * (i % 5 == si ? 1.4 : 0.7);
                KlineRow raw = new KlineRow(symbol, days.get(i),
                        close * 0.995, close * 1.01, close * 0.99, close, volume, 5e8 + i * 1e5);
                batch.add(EnrichedRow.builder(raw, raw)
                        .streaks(new LimitStreak(0, 0))
                        .turnoverRate(1.5)
                        .build());
            }
            if (batch.size() >= 50) {
                repository.upsert(batch);
                batch.clear();
            }
        }
        repository.upsert(batch);
    }

    static void seedInstruments() throws Exception {
        Schema schema = new Schema.Parser().parse("""
                {"type":"record","name":"instruments","fields":[
                  {"name":"symbol","type":"string"},
                  {"name":"name","type":"string"},
                  {"name":"float_shares","type":"double"},
                  {"name":"total_shares","type":"double"}
                ]}""");
        Path file = dataDir.resolve("instruments").resolve("instruments.parquet");
        Files.createDirectories(file.getParent());
        try (var writer = AvroParquetWriter.<GenericRecord>builder(new LocalOutputFile(file))
                .withSchema(schema).build()) {
            for (int si = 0; si < SYMBOLS.size(); si++) {
                GenericRecord rec = new GenericData.Record(schema);
                rec.put("symbol", SYMBOLS.get(si));
                rec.put("name", "种子标的" + si);
                rec.put("float_shares", 1e9 * (si + 1));
                rec.put("total_shares", 1.2e9 * (si + 1));
                writer.write(rec);
            }
        }
    }

    static void writeMarker() throws Exception {
        Map<String, Object> marker = Map.of(
                "state", "ready",
                "generation", generation,
                "updated_at_ns", System.nanoTime());
        Files.writeString(dataDir.resolve(".matrix_generation_stock.json"),
                JSON.writeValueAsString(marker), StandardCharsets.UTF_8);
    }

    static Path createTempDir(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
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
