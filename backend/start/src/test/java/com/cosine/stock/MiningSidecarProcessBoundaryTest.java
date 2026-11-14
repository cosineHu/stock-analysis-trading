package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleUnaryOperator;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.io.LocalOutputFile;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M4.5 票01：mining sidecar 进程边界接缝测试（ADR-0007 首个落地）。
 *
 * <p>合成小 DATA_DIR（2 标的 × 225 交易日 enriched 分区 + generation marker +
 * instruments + 空自定义族目录）→ 直接 spawn {@code python scripts/sidecar/
 * mining_worker.py} 喂 payload 信封。断言面（只测外部行为，不测 TSP 内部）：
 * <ol>
 *   <li>事件流：stdout 逐行 JSONL 全部可解析，progress 线 + 末行 result 终态；</li>
 *   <li>终态：exit 0 + result.status ∈ {succeeded, succeeded_with_budget_exhausted}
 *       （exploratory 单因子冒烟可能 budget 耗尽）；</li>
 *   <li>落盘：DATA_DIR/research/mining/runs/{id}/ 下 manifest.json（终态一致）+
 *       summary.json（status/elapsed_ms/worker 遥测）+ events.jsonl（≥1 行）+
 *       四个 artifact parquet（factors/correlation/candidates/folds）；</li>
 *   <li>协作取消：启动后写取消信号文件 → 进程 exit 0 + 终态 cancelled（≤120s 观测窗）；
 *       worker 无内部超时——Java 门房超时上限（app.mining.run-timeout-minutes，
 *       票03）到期 destroy；本测试以 waitFor 限时兜底防挂死；</li>
 *   <li>python 不可用时 assumeTrue 显式跳过（CI 无 python 不红）。</li>
 * </ol>
 *
 * <p>数据面说明：exploratory 档 1 个外层 fold 要求 219 根 enriched 交易 bar
 * （outer_train 126 + purge 30 + outer_test 63，vendored NestedValidationConfig），
 * 故种子取 225 日（>60 日冒烟窗的裁量偏差，见票01 汇报）；价格用正弦震荡 +
 * 慢漂移，使 MA 金叉 benchmark fold 可真实评估（单调序列无信号则全部 fold skipped）。
 * 纯进程边界测试：worker 不触 PG/Redis，无 Testcontainers。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MiningSidecarProcessBoundaryTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final String PYTHON = System.getProperty("mining.python",
            System.getenv().getOrDefault("MINING_PYTHON", "python"));

    /** exploratory 1 外层 fold 最少 219 bar（126+30+63），留 6 日余量。 */
    static final int TRADING_DAYS = 225;
    static final List<String> SYMBOLS = List.of("600001.SH", "000002.SZ");
    static final String RUN_FULL = "sidecar-run-full-01";
    static final String RUN_CANCEL = "sidecar-run-cancel-01";

    @TempDir
    static Path dataDir;

    static String generation;

    @BeforeAll
    static void seedDataDir() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(),
                "python 不可用（app.mining.python 面跳过，CI 无 python 不红）");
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

    // ---------------- python 守卫 ----------------

    /** python 可执行 + sidecar 关键依赖（numpy/polars/duckdb/psutil/pydantic 链）可用才跑。 */
    static boolean pythonAvailable() {
        try {
            Process p = new ProcessBuilder(PYTHON, "-c",
                    "import numpy, polars, duckdb, psutil, pydantic, pydantic_settings")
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

    // ---------------- 合成 DATA_DIR ----------------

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

    /** 震荡 + 慢漂移收盘价：MA5/MA20 反复金叉（benchmark fold 可评估）、动量有截面差。 */
    static double closeAt(int dayIndex, int symbolIndex) {
        double wave = 1.0 + 0.18 * Math.sin(dayIndex / 5.0 + symbolIndex * 1.7)
                + 0.08 * Math.sin(dayIndex / 2.1 + symbolIndex);
        return (10.0 + symbolIndex * 3.0 + dayIndex * 0.01) * wave;
    }

    static void seedEnriched() {
        ParquetEnrichedRepository repository = new ParquetEnrichedRepository(dataDir.toString());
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

    /** 矩阵 instrument 列解析源（float_shares/total_shares/name）。 */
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

    // ---------------- worker spawn ----------------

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

    /** spawn worker：stdin 喂信封 + stdout 逐行收集（读线程句柄随行，断言前 join 排空）。 */
    record WorkerRun(Process process, List<String> stdoutLines, Thread reader) {

        /** 等读线程排空管道（进程退出 ≠ 管道排空——末行断言前必须 join）。 */
        void awaitDrain() throws InterruptedException {
            reader.join(5000);
        }
    }

    WorkerRun spawn(String runId) throws IOException {
        Map<String, Object> envelope = Map.of(
                "run_id", runId,
                "data_dir", dataDir.toAbsolutePath().toString(),
                "cancel_file", dataDir.resolve(runId + ".cancel").toAbsolutePath().toString(),
                "data_fingerprint", Map.of(
                        "asset_type", "stock",
                        "generation", generation,
                        "latest_enriched_date", ""),
                "payload", Map.of(
                        "factor_names", List.of("momentum_20d"),
                        "strategy_ids", List.of("ma_golden_cross"),
                        "symbols", SYMBOLS,
                        "asset_type", "stock",
                        "budget_profile", "exploratory",
                        "require_regime", false,
                        "forward_horizon", 5,
                        "max_combination_factors", 1,
                        "beam_width", 2,
                        "max_finalists", 2));
        ProcessBuilder pb = new ProcessBuilder(PYTHON, workerScript().toAbsolutePath().toString());
        // ADR-0007 受管面环境契约：白名单 env（Windows 基础面 + PATH + 行缓冲），
        // 宿主其余变量（含密钥类）不进 sidecar——审查 S2，票03 门房须兑现同款
        Map<String, String> env = pb.environment();
        env.clear();
        for (String key : new String[] {"PATH", "PYTHONUNBUFFERED", "SYSTEMROOT",
                "SYSTEMDRIVE", "COMSPEC", "TEMP", "TMP",
                "APPDATA",  // pip user-site（用户级 site-packages 解析依赖）
                "PYTHONPATH",
                "PROCESSOR_IDENTIFIER", "PROCESSOR_ARCHITECTURE",  // polars _SUPPORTS_CPUID 门（platform.machine 读它）
                "NUMBER_OF_PROCESSORS", "OS",
                // PROCESSOR_IDENTIFIER：polars _cpu_check 的 CPU 特征来源，缺失即 RuntimeError
        }) {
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
                 BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (lines) {
                        lines.add(line);
                    }
                }
            } catch (IOException ignored) {
                // 进程退出：读线程结束
            }
        }, "sidecar-stdout-reader");
        reader.setDaemon(true);
        reader.start();
        try (var stdin = process.getOutputStream()) {
            stdin.write(JSON.writeValueAsBytes(envelope));
            stdin.write('\n');
            stdin.flush();
        }
        return new WorkerRun(process, lines, reader);
    }

    /** waitFor 限时兜底（防挂死），超时强杀并失败。 */
    static void awaitExit(WorkerRun run, long timeout, TimeUnit unit, String label)
            throws InterruptedException {
        if (!run.process().waitFor(timeout, unit)) {
            run.process().destroyForcibly();
            throw new AssertionError(label + " worker did not exit within " + timeout + " "
                    + unit + "; stdout=" + snapshot(run.stdoutLines()));
        }
        run.awaitDrain();   // 审查 S1：排空读线程后再断言末行
    }

    static List<String> snapshot(List<String> lines) {
        synchronized (lines) {
            return new ArrayList<>(lines);
        }
    }

    static JsonNode parseLine(String line) {
        try {
            return JSON.readTree(line);
        } catch (IOException e) {
            throw new AssertionError("stdout 事件行不可解析: " + line, e);
        }
    }

    // ---------------- AC ----------------

    @Test
    @Timeout(660)
    void workerRunEmitsJsonlAndSucceedsWithArtifactsOnDisk() throws Exception {
        WorkerRun run = spawn(RUN_FULL);
        awaitExit(run, 600, TimeUnit.SECONDS, "full run");
        assertThat(run.process().exitValue()).as("worker exit code").isZero();

        List<String> lines = snapshot(run.stdoutLines());
        assertThat(lines).as("stdout 事件行数").hasSizeGreaterThanOrEqualTo(2);
        List<JsonNode> events = lines.stream().map(MiningSidecarProcessBoundaryTest::parseLine).toList();
        for (JsonNode event : events.subList(0, events.size() - 1)) {
            assertThat(event.get("type").asText()).as("progress 线 type").isEqualTo("progress");
            assertThat(event.has("payload")).isTrue();
        }
        JsonNode terminal = events.get(events.size() - 1);
        assertThat(terminal.get("type").asText()).as("末行 type").isEqualTo("result");
        JsonNode result = terminal.get("payload");
        assertThat(result.get("status").asText())
                .isIn("succeeded", "succeeded_with_budget_exhausted");
        assertThat(result.get("worker").get("peak_rss_bytes").asLong())
                .as("rss_sampler 峰值遥测").isPositive();
        assertThat(result.get("elapsed_ms").asDouble()).isPositive();

        Path runDir = dataDir.resolve("research").resolve("mining").resolve("runs").resolve(RUN_FULL);
        JsonNode manifest = JSON.readTree(Files.readString(runDir.resolve("manifest.json")));
        assertThat(manifest.get("status").asText())
                .as("manifest 终态与 result 一致").isEqualTo(result.get("status").asText());
        JsonNode artifacts = manifest.get("artifacts");
        for (String name : List.of("factors", "correlation", "candidates", "folds")) {
            assertThat(artifacts.has(name)).as("manifest 登记产物 " + name).isTrue();
            assertThat(Files.isRegularFile(runDir.resolve(name + ".parquet")))
                    .as("产物 parquet 落盘 " + name).isTrue();
        }
        JsonNode summary = JSON.readTree(Files.readString(runDir.resolve("summary.json")));
        assertThat(summary.get("status").asText()).isEqualTo(result.get("status").asText());
        assertThat(summary.get("elapsed_ms").asDouble()).isPositive();
        assertThat(Files.readString(runDir.resolve("events.jsonl")).split("\n").length)
                .as("events.jsonl 审计行数").isGreaterThanOrEqualTo(3);
    }

    @Test
    @Timeout(150)
    void cancelFileTriggersCooperativeExitWithinWindow() throws Exception {
        WorkerRun run = spawn(RUN_CANCEL);
        // 启动后立即写取消信号文件（worker 首个 cancel 检查点在 panel 相开始处）
        Thread.sleep(250);
        Files.writeString(dataDir.resolve(RUN_CANCEL + ".cancel"), "cancel",
                StandardCharsets.UTF_8);
        awaitExit(run, 120, TimeUnit.SECONDS, "cancel run");
        assertThat(run.process().exitValue())
                .as("协作取消退出码 0（不依赖进程强杀）").isZero();

        List<String> lines = snapshot(run.stdoutLines());
        assertThat(lines).isNotEmpty();
        JsonNode terminal = parseLine(lines.get(lines.size() - 1));
        assertThat(terminal.get("type").asText()).isEqualTo("result");
        assertThat(terminal.get("payload").get("status").asText())
                .as("终态 cancelled").isEqualTo("cancelled");

        JsonNode manifest = JSON.readTree(Files.readString(
                dataDir.resolve("research").resolve("mining").resolve("runs")
                        .resolve(RUN_CANCEL).resolve("manifest.json")));
        assertThat(manifest.get("status").asText()).isEqualTo("cancelled");
    }
}
