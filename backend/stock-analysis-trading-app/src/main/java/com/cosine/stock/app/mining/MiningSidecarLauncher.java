package com.cosine.stock.app.mining;

import com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 受管 mining sidecar 门房（票 M4.5-03 任务①；ADR-0007 首个落地）：
 * 每任务一进程直跑 {@code scripts/sidecar/mining_worker.py}（票01 产物，协议纪律：
 * stdin 写完信封 JSON 立即关闭——worker 读至 EOF 才开跑；stdout 逐行 JSONL：
 * progress 事件 + 末行 result 终态）。
 *
 * <p>生命周期（单 run）：
 * <ol>
 *   <li><b>全局互斥</b>：{@link Semaphore}(1) acquire 后才 spawn——全局并发 1
 *       （RSS 预算语义，spec 用户故事 17）。<b>单处裁决</b>：Semaphore 在本类，
 *       {@code MiningQuotaService} 只管策略闸（日配额 429/单用户并发 1）——排队
 *       等待是执行面语义，拒绝是策略面语义，两闸不合并；</li>
 *   <li><b>spawn</b>：ProcessBuilder（app.mining.python + worker 脚本绝对路径——
 *       测试与生产同源解析），<b>环境白名单</b>（PATH/PYTHONUNBUFFERED/SYSTEMROOT/
 *       SYSTEMDRIVE/COMSPEC/TEMP/TMP/APPDATA/PYTHONPATH/PROCESSOR_IDENTIFIER/
 *       PROCESSOR_ARCHITECTURE/NUMBER_OF_PROCESSORS/OS，其余 env 一律不传——
 *       密钥零进入红线，票01 边界测试同款清单）；stderr INHERIT（日志不走事件通道）；</li>
 *   <li><b>stdin</b>：信封 JSON（{run_id, data_dir, payload:{请求字段,
 *       require_regime:false 固定}, cancel_file, data_fingerprint:{asset_type,
 *       generation, latest_enriched_date}——<b>顶层固化</b>}）写完立即关闭；</li>
 *   <li><b>stdout 读线程</b>：逐行解析 JSONL——progress 入 registry 事件历史
 *       （SSE 回放面）；result → 终态归一输入；error 行 → failed 归一输入；</li>
 *   <li><b>超时兜底</b>：app.mining.run-timeout-minutes 到期 destroyForcibly →
 *       failed 终态（worker 无内部超时——协作取消不依赖强杀）；</li>
 *   <li><b>终态归一</b>：result.status ∈ 六终态白名单 → 原样归一（0=成功或取消
 *       与否不改变 result 语义）；超时/无 result 行/异常 → failed。归一后
 *       registry.complete（内存 + PG 双写 + summary/artifact_paths 回写）。</li>
 * </ol>
 *
 * <p>artifact_paths 索引面：result 载荷 {@code artifacts}（产物名清单）→
 * RunStore 绝对路径（{@code DATA_DIR/research/mining/runs/{run_id}/{name}.parquet}）。
 */
@Component
public class MiningSidecarLauncher {

    private static final Logger log = LoggerFactory.getLogger(MiningSidecarLauncher.class);

    static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 环境白名单（票01 边界测试同款清单；审查 S2 红线：宿主其余变量含密钥类
     * 一律不进 sidecar）。PYTHONUNBUFFERED 强制置 1（stdout JSONL 逐行 flush）。
     * LC_CTYPE：JDK Linux ProcessBuilder 在 env.clear() 后仍会注入（JDK 默认
     * locale 面，CI run#60 实证）——白名单明示而非宿主泄漏。
     */
    private static final String[] ENV_WHITELIST = {
            "PATH", "PYTHONUNBUFFERED", "SYSTEMROOT", "SYSTEMDRIVE", "COMSPEC",
            "TEMP", "TMP", "APPDATA", "PYTHONPATH",
            "PROCESSOR_IDENTIFIER", "PROCESSOR_ARCHITECTURE",
            "NUMBER_OF_PROCESSORS", "OS", "LC_CTYPE",
    };

    /** worker result.status 可归一终态（六终态白名单；V20 CHECK 同集）。 */
    private static final Set<String> TERMINAL_STATUSES = Set.of(
            MiningRunIndexRepository.STATUS_SUCCEEDED,
            MiningRunIndexRepository.STATUS_SUCCEEDED_BUDGET_EXHAUSTED,
            MiningRunIndexRepository.STATUS_FAILED,
            MiningRunIndexRepository.STATUS_CANCELLED,
            MiningRunIndexRepository.STATUS_INTERRUPTED,
            MiningRunIndexRepository.STATUS_SKIPPED_PREREQUISITE);

    private final MiningSidecarProperties properties;
    private final MiningDataPlane dataPlane;
    private final MiningRunRegistry registry;

    /** 全局并发互斥（1；单处裁决见类注释）。 */
    private final Semaphore globalSlots = new Semaphore(1);

    /** launch 编排线程（每 run 一虚拟线程：信号量等待 + spawn + 管道排空）。 */
    private final ExecutorService executor;

    /** worker 脚本解析缓存（null = 未解析）。 */
    private volatile Path workerScript;

    public MiningSidecarLauncher(MiningSidecarProperties properties, MiningDataPlane dataPlane,
                                 MiningRunRegistry registry) {
        this.properties = properties;
        this.dataPlane = dataPlane;
        this.registry = registry;
        ThreadFactory factory = Thread.ofVirtual().name("mining-sidecar-launch-", 0).factory();
        this.executor = Executors.newThreadPerTaskExecutor(factory);
    }

    /**
     * 编排一个 run（异步）：全局槽排队 → running → spawn → 事件流 → 终态归一 →
     * 配额句柄回吐。调用即返回（提交面不等计算）。
     */
    public void launch(MiningRunRegistry.MiningRun run, Map<String, Object> requestFields,
                       MiningQuotaService.ReleaseHandle quotaHandle) {
        executor.execute(() -> {
            try {
                globalSlots.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                registry.complete(run, MiningRunIndexRepository.STATUS_FAILED,
                        JSON.valueToTree(Map.of("status",
                                MiningRunIndexRepository.STATUS_FAILED,
                                "error", "launcher shutdown while awaiting global slot")),
                        null);
                if (quotaHandle != null) {
                    quotaHandle.release();
                }
                return;
            }
            try {
                runOne(run, requestFields);
            } finally {
                globalSlots.release();
                if (quotaHandle != null) {
                    quotaHandle.release();
                }
            }
        });
    }

    // ─────────────────────────────────────────────── 单 run 编排

    private void runOne(MiningRunRegistry.MiningRun run, Map<String, Object> requestFields) {
        boolean timedOut = false;
        try {
            // 数据面校验/信封构建先于进程创建——失败不产生孤儿 sidecar
            Map<String, Object> envelope = envelope(run, requestFields);
            Process process = startProcess();
            run.process(process);
            // markRunning 在 spawn 成功后（spawn 失败走 queued → failed，白名单内）
            registry.markRunning(run);

            ResultBox box = new ResultBox();
            Thread reader = startReader(process, run, box);
            writeEnvelope(process, envelope);   // 写完即关 stdin（worker 读至 EOF 才开跑）

            Duration timeout = properties.getRunTimeoutMinutes();
            boolean exited = timeout.isZero() || timeout.isNegative()
                    ? process.waitFor() >= 0
                    : process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!exited) {
                timedOut = true;
                log.warn("mining run {} exceeded run-timeout ({}), destroying sidecar process",
                        run.runId(), timeout);
                process.destroyForcibly();
                process.waitFor(15, TimeUnit.SECONDS);
            }
            reader.join(10_000);   // 排空管道后再归一末行（票01 awaitDrain 同款纪律）
            settle(run, box, timedOut, process.exitValue());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(run, "launcher interrupted during run orchestration");
        } catch (Exception e) {
            // 数据面就绪失败/进程起不来/stdin 断裂……编排层异常统一 failed 终态
            log.error("mining run {} orchestration failed", run.runId(), e);
            fail(run, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    /** 信封组装（协议形状与票01 worker/main 逐字对齐；data_fingerprint 顶层固化）。 */
    Map<String, Object> envelope(MiningRunRegistry.MiningRun run,
                                 Map<String, Object> requestFields) {
        Map<String, Object> payload = new LinkedHashMap<>(requestFields);
        payload.put("require_regime", false);   // 本仓无 regime 数据面，一律 false
        MiningDataPlane.Fingerprint fingerprint = dataPlane.fingerprint(
                str(requestFields.get("asset_type"), "stock"));
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("run_id", run.runId());
        envelope.put("data_dir", dataPlane.dataDir().toString());
        envelope.put("cancel_file", run.cancelFile().toString());
        envelope.put("data_fingerprint", Map.of(
                "asset_type", fingerprint.assetType(),
                "generation", fingerprint.generation(),
                "latest_enriched_date", fingerprint.latestEnrichedDate()));
        envelope.put("payload", payload);
        return envelope;
    }

    /** spawn：白名单 env + stderr INHERIT + stdout 管道（事件通道）。 */
    private Process startProcess() throws IOException {
        ProcessBuilder pb = new ProcessBuilder(properties.getPython(),
                resolveWorkerScript().toAbsolutePath().toString());
        Map<String, String> env = pb.environment();
        env.clear();
        for (String key : ENV_WHITELIST) {
            String value = System.getenv(key);
            if (value != null) {
                env.put(key, value);
            }
        }
        env.put("PYTHONUNBUFFERED", "1");
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        return pb.start();
    }

    /** stdin 写信封后立即关闭（worker 读至 EOF 才开跑——协议纪律）。 */
    private void writeEnvelope(Process process, Map<String, Object> envelope) throws IOException {
        try (var stdin = process.getOutputStream()) {
            stdin.write(JSON.writeValueAsBytes(envelope));
            stdin.write('\n');
            stdin.flush();
        }
    }

    /** stdout 读线程：逐行 JSONL——progress 入历史；result/error 行捕获待归一。 */
    private Thread startReader(Process process, MiningRunRegistry.MiningRun run, ResultBox box) {
        Thread reader = new Thread(() -> {
            try (var reader2 = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader2.readLine()) != null) {
                    JsonNode node;
                    try {
                        node = JSON.readTree(line);
                    } catch (IOException e) {
                        log.warn("mining run {} non-JSON stdout line dropped: {}",
                                run.runId(), abbreviate(line));
                        continue;
                    }
                    String type = node.path("type").asText("");
                    switch (type) {
                        case "progress" -> registry.appendEvent(run,
                                MiningRunRegistry.MiningRunEvents.PROGRESS, node.path("payload"));
                        case "result" -> box.result(node.path("payload"));
                        case "error" -> box.error(node.path("message").asText("worker error"));
                        default -> log.warn("mining run {} unknown stdout event type '{}': {}",
                                run.runId(), type, abbreviate(line));
                    }
                }
            } catch (IOException ignored) {
                // 进程退出：读线程自然结束（管道关闭）
            }
        }, "mining-sidecar-stdout-" + run.runId());
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    /**
     * 终态归一（幂等——registry.complete 首写胜）：
     * 超时 → failed；result.status ∈ 白名单 → 原样；其余 → failed。
     */
    private void settle(MiningRunRegistry.MiningRun run, ResultBox box, boolean timedOut,
                        int exitCode) {
        if (timedOut) {
            fail(run, "run 超时（app.mining.run-timeout-minutes）已 destroy sidecar 进程");
            return;
        }
        JsonNode result = box.result;
        if (result != null && result.isObject()) {
            String status = result.path("status").asText("");
            if (TERMINAL_STATUSES.contains(status)) {
                registry.complete(run, status, result, artifactPaths(run, result));
                log.info("mining run {} settled: {} (exit {})", run.runId(), status, exitCode);
                return;
            }
            fail(run, "worker result status 不在终态白名单: " + status);
            return;
        }
        if (box.errorMessage != null) {
            fail(run, box.errorMessage);
            return;
        }
        fail(run, "sidecar 进程退出码 " + exitCode + " 但无 result 终态行");
    }

    private void fail(MiningRunRegistry.MiningRun run, String message) {
        registry.complete(run, MiningRunIndexRepository.STATUS_FAILED,
                JSON.valueToTree(Map.of(
                        "status", MiningRunIndexRepository.STATUS_FAILED,
                        "error", message)),
                null);
        log.warn("mining run {} settled: failed ({})", run.runId(), message);
    }

    /** result.artifacts（产物名清单）→ RunStore 绝对路径清单（PG artifact_paths 面）。 */
    private List<String> artifactPaths(MiningRunRegistry.MiningRun run, JsonNode result) {
        List<String> names = new ArrayList<>();
        result.path("artifacts").forEach(name -> names.add(name.asText()));
        if (names.isEmpty()) {
            return null;
        }
        Path runDir = dataPlane.dataDir().resolve("research").resolve("mining")
                .resolve("runs").resolve(run.runId());
        return names.stream().map(name -> runDir.resolve(name + ".parquet").toString()).toList();
    }

    /**
     * worker 脚本解析（测试与生产同源）：app.mining.worker-script 覆盖（测试注入
     * 桩 worker）优先；缺省从 cwd 逐级向上解析仓库内 scripts/sidecar/mining_worker.py
     * （票01 边界测试同款算法）。
     */
    Path resolveWorkerScript() {
        Path cached = workerScript;
        if (cached != null) {
            return cached;
        }
        String override = properties.getWorkerScript();
        if (override != null && !override.isBlank()) {
            Path path = Paths.get(override).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path)) {
                throw new IllegalStateException("app.mining.worker-script 指向的文件不存在: " + path);
            }
            workerScript = path;
            return path;
        }
        for (Path dir = Paths.get("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("scripts").resolve("sidecar")
                    .resolve("mining_worker.py");
            if (Files.isRegularFile(candidate)) {
                workerScript = candidate;
                return candidate;
            }
        }
        throw new IllegalStateException("scripts/sidecar/mining_worker.py 不在仓库内（cwd 错误）");
    }

    /** 进程句柄兜底（关停面：活跃 run 全部 destroy，不遗留孤儿 sidecar）。 */
    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
        for (MiningRunRegistry.MiningRun run : registry.activeRuns()) {
            Process process = run.process();
            if (process != null && process.isAlive()) {
                log.warn("mining run {} sidecar process destroyed on shutdown", run.runId());
                process.destroyForcibly();
            }
        }
    }

    private static String str(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank()
                ? fallback : String.valueOf(value);
    }

    private static String abbreviate(String line) {
        return line.length() <= 200 ? line : line.substring(0, 200) + "...";
    }

    /** result/error 行捕获（读线程与归一线程交接）。 */
    static final class ResultBox {
        volatile JsonNode result;
        volatile String errorMessage;

        void result(JsonNode payload) {
            this.result = payload;
        }

        void error(String message) {
            this.errorMessage = message;
        }
    }
}
