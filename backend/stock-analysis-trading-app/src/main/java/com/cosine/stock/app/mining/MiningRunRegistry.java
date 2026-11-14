package com.cosine.stock.app.mining;

import com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 挖掘 run 注册表（票 M4.5-03 任务②；M4 {@code BacktestJobRegistry} 同款内存态
 * 模式 + PG 索引双写）：
 *
 * <ul>
 *   <li><b>内存态</b>：runId → run（进程句柄/事件历史/状态/终态 summary）——
 *       SSE 读面与 cancel 信号面（进程句柄仅 launcher 触碰）；</li>
 *   <li><b>PG 索引双写</b>：注册 insert queued → launch running → 终态迁移
 *       （{@link MiningRunIndexRepository} 状态机白名单 fail-closed）+
 *       summary/artifact_paths 回写。PG 是授权/列表/去重索引（文件 RunStore 为
 *       sidecar 原生权威），双写失败降级 WARN 留痕不阻断内存态（权威面不在此）；</li>
 *   <li><b>事件历史</b>：per-run 追加式、1 基序号，{@link #eventsFrom} 支撑
 *       Last-Event-ID 游标回放（新连接从 0 回放/断线从游标续传，票04 SSE 消费）；</li>
 *   <li><b>终态留存</b>：终态 run 不清理（供 result 查询/回放；体量受
 *       quota.mining.daily 约束，跨重启事实面在 PG + 文件 RunStore）；</li>
 *   <li><b>签名去重归口</b>：{@link #findActiveBySignature}（PG 查询）——命中
 *       未终态 run → 提交方 400（{@link MiningRunExe} 归口，force 重跑绕行）。</li>
 * </ul>
 *
 * <p>启动恢复不在本类：{@code MiningRunIndexStartupRecovery}（票02）已在
 * context refresh 内把 PG 悬挂行出清 interrupted，与本类「内存空 + PG 非终态 =
 * 悬挂」的前提闭环。
 */
@Component
public class MiningRunRegistry {

    private static final Logger log = LoggerFactory.getLogger(MiningRunRegistry.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private final MiningRunIndexRepository repository;
    private final Map<String, MiningRun> runs = new ConcurrentHashMap<>();

    public MiningRunRegistry(MiningRunIndexRepository repository) {
        this.repository = repository;
    }

    // ─────────────────────────────────────────────── 注册 / 状态迁移（双写）

    /**
     * 注册新 run（内存 put + PG insert queued + queued 事件）：runId 由服务端门房
     * 生成；cancelFile 为取消信号文件路径（launcher 与 worker 的协作取消契约，
     * 票01 协议）。PG PK 冲突等失败 → 异常上抛（调用方回滚配额占位）。
     */
    public MiningRun register(long userId, String runId, String source, String signature,
                              String requestJson, Path cancelFile) {
        repository.insert(runId, userId, source, signature, requestJson);
        MiningRun run = new MiningRun(runId, userId, source, signature, requestJson, cancelFile);
        runs.put(runId, run);
        appendEvent(run, MiningRunEvents.QUEUED,
                Map.of("status", MiningRunEvents.QUEUED, "source", source));
        return run;
    }

    /**
     * launch 即 running（内存 + PG；PG CAS 0 行 = 竞态悬挂，WARN 留痕）。
     * <b>取消竞态防回退</b>（CI run#62 教训）：cancel 先于异步 markRunning 到达时
     * （spawn 慢/调度延迟），status 不得从 cancelling 覆写回 running——cancel 文件
     * 已写，worker 首个检查点将协作退出，状态机停在 cancelling。
     */
    public void markRunning(MiningRun run) {
        synchronized (run) {
            if (run.done || MiningRunEvents.CANCELLING.equals(run.status)) {
                return;
            }
            run.status = MiningRunEvents.RUNNING;
            run.startedAt = System.currentTimeMillis();
        }
        appendEvent(run, MiningRunEvents.RUNNING, Map.of("status", MiningRunEvents.RUNNING));
        writePgStatus(run, MiningRunIndexRepository.STATUS_RUNNING);
    }

    /**
     * 终态发布（幂等，首写胜）：PG 状态迁移 + summary/artifact_paths 回写先于
     * 内存发布——{@code done=true}（volatile）是可见性栅栏，读面（awaitDone 轮询/
     * SSE 泵）见到终态时 PG 双写已同步（CI run#60 教训：先 done 后 PG 会让轮询方
     * 读到 summaryJson=null）。terminalStatus 必为六终态之一（调用方归一）。
     */
    public synchronized void complete(MiningRun run, String terminalStatus, JsonNode summary,
                                      List<String> artifactPaths) {
        if (run.done) {
            return;
        }
        int updated = 0;
        try {
            updated = repository.updateStatus(run.userId, run.runId, terminalStatus);
        } catch (RuntimeException e) {
            log.error("mining run {} PG terminal status write failed", run.runId, e);
        }
        if (updated == 0) {
            log.warn("mining run {} PG terminal status write matched 0 rows ({} -> {})",
                    run.runId, run.status, terminalStatus);
        }
        try {
            if (summary != null) {
                repository.updateSummary(run.userId, run.runId, writeJson(summary));
            }
            if (artifactPaths != null) {
                repository.updateArtifactPaths(run.userId, run.runId, writeJson(artifactPaths));
            }
        } catch (RuntimeException e) {
            log.error("mining run {} PG summary/artifact write failed", run.runId, e);
        }
        run.finishTs = System.currentTimeMillis();
        appendEvent(run, terminalStatus, summary);
        run.terminalStatus = terminalStatus;
        run.summary = summary;
        run.done = true;
    }

    /**
     * 取消：同用户、未终态 → 写取消信号文件 + PG cancelling + 内存 cancelling，
     * 返回 true；run 不存在/他属/已终态 → false（跨用户不泄露存在性，票04 归口
     * 404 面）。queued 态取消：文件先于 spawn 就位，worker 首个 cancel 检查点
     * 协作退出（launcher 不跳过 spawn——退出码/终态归一路径保持单条）。
     */
    public boolean cancel(long userId, String runId) {
        MiningRun run = runs.get(runId);
        if (run == null || run.userId != userId || run.done) {
            return false;
        }
        synchronized (this) {
            if (run.done) {
                return false;
            }
            run.status = MiningRunEvents.CANCELLING;
            try {
                Files.writeString(run.cancelFile, "cancel", StandardCharsets.UTF_8);
            } catch (Exception e) {
                log.error("mining run {} cancel signal file write failed ({})",
                        run.runId, run.cancelFile, e);
            }
        }
        try {
            repository.updateStatus(run.userId, run.runId,
                    MiningRunIndexRepository.STATUS_CANCELLING);
        } catch (RuntimeException e) {
            log.error("mining run {} PG cancelling write failed", run.runId, e);
        }
        return true;
    }

    // ─────────────────────────────────────────────── 事件历史 / 回放

    /** 追加事件（1 基序号；回放序 = 产生序）。 */
    public long appendEvent(MiningRun run, String name, JsonNode payload) {
        synchronized (run) {
            run.events.add(new RunEvent(++run.eventSeq, name, payload));
            return run.eventSeq;
        }
    }

    public long appendEvent(MiningRun run, String name, Map<String, Object> payload) {
        return appendEvent(run, name, (JsonNode) JSON.valueToTree(payload));
    }

    /**
     * Last-Event-ID 游标回放：返回 {@code lastEventId} 之后的事件（新连接传 0 从头
     * 回放；断线重连传已收最大序号续传）。终态事件在历史尾部——游标消费方据此收流。
     */
    public List<RunEvent> eventsFrom(MiningRun run, long lastEventId) {
        synchronized (run) {
            return run.events.stream().filter(event -> event.id() > lastEventId).toList();
        }
    }

    // ─────────────────────────────────────────────── 查询

    /** 单 run（内存面；用户隔离谓词——跨用户/不存在 empty）。 */
    public Optional<MiningRun> find(long userId, String runId) {
        MiningRun run = runs.get(runId);
        return run != null && run.userId == userId ? Optional.of(run) : Optional.empty();
    }

    /** 全部活跃（未终态）run（launcher 关停面/面板消费）。 */
    public List<MiningRun> activeRuns() {
        return runs.values().stream().filter(run -> !run.done).toList();
    }

    /** signature 去重归口（PG 查询——同 user + signature 未终态占用；命中 → 400）。 */
    public Optional<MiningRunIndexRepository.MiningRunRow> findActiveBySignature(long userId,
                                                                                 String signature) {
        return repository.findActiveBySignature(userId, signature);
    }

    /** PG 索引行（result 查询的持久面；票04 控制器消费）。 */
    public Optional<MiningRunIndexRepository.MiningRunRow> indexRow(long userId, String runId) {
        return repository.findByUserAndRun(userId, runId);
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("mining payload serialization failed", e);
        }
    }

    private void writePgStatus(MiningRun run, String status) {
        try {
            if (repository.updateStatus(run.userId, run.runId, status) == 0) {
                log.warn("mining run {} PG status write matched 0 rows (-> {})",
                        run.runId, status);
            }
        } catch (RuntimeException e) {
            log.error("mining run {} PG status write failed (-> {})", run.runId, status, e);
        }
    }

    // ─────────────────────────────────────────────── 载体

    /** 单条事件（SSE 载体；id 即 Last-Event-ID 游标）。 */
    public record RunEvent(long id, String name, JsonNode payload) {
    }

    /** 事件名常量（progress 由 worker 透传；其余为编排生命周期面）。 */
    public static final class MiningRunEvents {
        public static final String QUEUED = "queued";
        public static final String RUNNING = "running";
        public static final String CANCELLING = "cancelling";
        public static final String PROGRESS = "progress";

        private MiningRunEvents() {
        }
    }

    /** 单个挖掘 run 的内存态（进程句柄由 launcher 写入；终态幂等首写胜）。 */
    public static final class MiningRun {
        private final String runId;
        private final long userId;
        private final String source;
        private final String signature;
        private final String requestJson;
        private final Path cancelFile;
        private final long createdAt = System.currentTimeMillis();
        private final List<RunEvent> events = new ArrayList<>();
        private volatile String status = MiningRunEvents.QUEUED;
        private volatile long startedAt;
        private volatile Process process;
        private volatile boolean done;
        private volatile String terminalStatus;
        private volatile JsonNode summary;
        private volatile long finishTs;
        private long eventSeq;

        MiningRun(String runId, long userId, String source, String signature,
                  String requestJson, Path cancelFile) {
            this.runId = runId;
            this.userId = userId;
            this.source = source;
            this.signature = signature;
            this.requestJson = requestJson;
            this.cancelFile = cancelFile;
        }

        public String runId() {
            return runId;
        }

        public long userId() {
            return userId;
        }

        public String source() {
            return source;
        }

        public String signature() {
            return signature;
        }

        public String requestJson() {
            return requestJson;
        }

        public Path cancelFile() {
            return cancelFile;
        }

        public long createdAt() {
            return createdAt;
        }

        /** 首次 running 纪元毫秒（0 = 未 launch——queued 态）。 */
        public long startedAt() {
            return startedAt;
        }

        public String status() {
            return done ? terminalStatus : status;
        }

        public boolean done() {
            return done;
        }

        public String terminalStatus() {
            return terminalStatus;
        }

        public JsonNode summary() {
            return summary;
        }

        /** sidecar 进程句柄（exitValue/存活断言消费；包私有写入）。 */
        public Process process() {
            return process;
        }

        void process(Process process) {
            this.process = process;
        }

        /** 终态 summary 快照（可空——终态事件载荷同源）。 */
        public List<RunEvent> eventHistory() {
            synchronized (this) {
                return new ArrayList<>(events);
            }
        }

        /** 终态纪元毫秒（0 = 未终态；投影 finished_at 面）。 */
        public long finishTimestamp() {
            return finishTs;
        }
    }
}
