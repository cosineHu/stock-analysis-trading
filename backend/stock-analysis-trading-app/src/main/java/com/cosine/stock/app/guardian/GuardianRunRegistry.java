package com.cosine.stock.app.guardian;

import com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 守护 run 注册表（票02；{@link com.cosine.stock.app.mining.MiningRunRegistry}
 * 双写模式换皮）：内存态（事件历史/状态/终态 summary——SSE 与轮询读面）+ PG
 * 索引双写（{@link GuardianRunIndexRepository} 白名单 fail-closed；PG 是授权/
 * 列表/单飞/调度去重索引）。双写失败降级留痕不阻断内存态（权威面不在此）。
 *
 * <p>与 Mining 版的三处差异：①取消信号 = 进程内 volatile 标志（复验为进程内
 * 虚拟线程编排，无子进程可写信号文件，票04 在策略边界检查）；②单飞查询全局
 * 跨用户（{@link #findAnyActive}，上游 api/guardian.py:322-324 同语义——前端
 * 按钮禁用依赖 active_run 非空）；③启动恢复由
 * GuardianRunIndexStartupRecovery @PostConstruct 出清（本类「内存空 + PG
 * 非终态 = 悬挂」前提闭环）。
 */
@Component
public class GuardianRunRegistry {

    private static final Logger log = LoggerFactory.getLogger(GuardianRunRegistry.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private final GuardianRunIndexRepository repository;
    private final Map<String, GuardianRun> runs = new ConcurrentHashMap<>();

    public GuardianRunRegistry(GuardianRunIndexRepository repository) {
        this.repository = repository;
    }

    // ── 注册 / 状态迁移（双写）──

    /** 注册新 run（内存 put + PG insert queued + queued 事件）。PG 冲突即异常上抛。 */
    public GuardianRun register(long userId, String runId, String source, String signature,
                                String requestJson) {
        repository.insert(runId, userId, source, signature, requestJson);
        GuardianRun run = new GuardianRun(runId, userId, source, signature, requestJson);
        runs.put(runId, run);
        appendEvent(run, GuardianRunEvents.QUEUED,
                Map.of("status", GuardianRunEvents.QUEUED, "source", source));
        return run;
    }

    /**
     * running（内存 + PG CAS 0 行 WARN 留痕）。取消竞态防回退（mining CI 教训
     * 同款）：cancel 先到时不得从 cancelling 覆写回 running。
     */
    public void markRunning(GuardianRun run) {
        synchronized (run) {
            if (run.done || GuardianRunEvents.CANCELLING.equals(run.status)) {
                return;
            }
            run.status = GuardianRunEvents.RUNNING;
            run.startedAt = System.currentTimeMillis();
        }
        appendEvent(run, GuardianRunEvents.RUNNING,
                Map.of("status", GuardianRunEvents.RUNNING));
        writePgStatus(run, GuardianRunIndexRepository.STATUS_RUNNING);
    }

    /**
     * 终态发布（幂等首写胜；PG 先于内存 done 栅栏——CI run#60 教训同款：轮询方
     * 见到终态时 PG summary 已落）。error 仅 failed 携带。
     */
    public synchronized void complete(GuardianRun run, String terminalStatus,
                                      JsonNode summary, String error) {
        if (run.done) {
            return;
        }
        try {
            if (repository.updateStatus(run.userId, run.runId, terminalStatus) == 0) {
                log.warn("guardian run {} PG terminal status write matched 0 rows ({} -> {})",
                        run.runId, run.status, terminalStatus);
            }
            if (summary != null) {
                repository.updateSummary(run.userId, run.runId, writeJson(summary));
            }
            if (error != null) {
                repository.updateError(run.userId, run.runId, error);
            }
        } catch (RuntimeException e) {
            log.error("guardian run {} PG terminal write failed", run.runId, e);
        }
        run.finishTs = System.currentTimeMillis();
        appendEvent(run, terminalStatus, summary);
        run.terminalStatus = terminalStatus;
        run.summary = summary;
        run.error = error;
        run.done = true;
    }

    /**
     * 取消：本人、未终态 → 置取消标志（票04 在策略边界协作退出）+ PG/内存
     * cancelling，返回 true；不存在/他属/已终态 → false（跨用户不泄露存在性）。
     */
    public boolean cancel(long userId, String runId) {
        GuardianRun run = runs.get(runId);
        if (run == null || run.userId != userId || run.done) {
            return false;
        }
        synchronized (run) {
            if (run.done) {
                return false;
            }
            run.status = GuardianRunEvents.CANCELLING;
            run.cancelRequested = true;
        }
        try {
            repository.updateStatus(run.userId, run.runId,
                    GuardianRunIndexRepository.STATUS_CANCELLING);
        } catch (RuntimeException e) {
            log.error("guardian run {} PG cancelling write failed", run.runId, e);
        }
        appendEvent(run, GuardianRunEvents.CANCELLING,
                Map.of("status", GuardianRunEvents.CANCELLING));
        return true;
    }

    // ── 事件历史 / 回放 ──

    public long appendEvent(GuardianRun run, String name, JsonNode payload) {
        synchronized (run) {
            run.events.add(new RunEvent(++run.eventSeq, name, payload));
            return run.eventSeq;
        }
    }

    public long appendEvent(GuardianRun run, String name, Map<String, Object> payload) {
        return appendEvent(run, name, (JsonNode) JSON.valueToTree(payload));
    }

    /** Last-Event-ID 游标回放（新连接 0 从头；断线传已收最大序号续传）。 */
    public List<RunEvent> eventsFrom(GuardianRun run, long lastEventId) {
        synchronized (run) {
            return run.events.stream().filter(event -> event.id() > lastEventId).toList();
        }
    }

    // ── 查询 ──

    /** 单 run（内存面 + 隔离谓词；跨用户/不存在 empty）。 */
    public Optional<GuardianRun> find(long userId, String runId) {
        GuardianRun run = runs.get(runId);
        return run != null && run.userId == userId ? Optional.of(run) : Optional.empty();
    }

    /** 全部活跃 run（跨用户；单飞/lab report last_run 消费）。 */
    public List<GuardianRun> activeRuns() {
        return runs.values().stream().filter(run -> !run.done).toList();
    }

    /** 全局单飞查询（PG 面——跨进程重启后内存为空时仍准确）。 */
    public Optional<GuardianRunIndexRepository.GuardianRunRow> findAnyActive() {
        return repository.findAnyActive();
    }

    /** scheduled 同指纹去重（PG 面）。 */
    public Optional<GuardianRunIndexRepository.GuardianRunRow> findActiveBySignature(
            String signature) {
        return repository.findActiveBySignature(signature);
    }

    /** run_id 已存在（调度 claim 幂等：同日 claim 行即 already_claimed）。 */
    public boolean existsClaim(String runId) {
        return repository.existsByRunId(runId);
    }

    /** PG 索引行（重启后 runs/{id} 详情兜底面）。 */
    public Optional<GuardianRunIndexRepository.GuardianRunRow> indexRow(long userId,
                                                                        String runId) {
        return repository.findByUserAndRun(userId, runId);
    }

    /** 该用户 run 列表（PG 面；控制器 /runs 消费）。 */
    public List<GuardianRunIndexRepository.GuardianRunRow> recentByUser(long userId, int limit) {
        return repository.findRecentByUser(userId, limit);
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("guardian payload serialization failed", e);
        }
    }

    private void writePgStatus(GuardianRun run, String status) {
        try {
            if (repository.updateStatus(run.userId, run.runId, status) == 0) {
                log.warn("guardian run {} PG status write matched 0 rows (-> {})",
                        run.runId, status);
            }
        } catch (RuntimeException e) {
            log.error("guardian run {} PG status write failed (-> {})", run.runId, status, e);
        }
    }

    // ── 载体 ──

    /** 单条事件（SSE 载体；id 即 Last-Event-ID 游标）。 */
    public record RunEvent(long id, String name, JsonNode payload) {
    }

    /** 事件名常量（progress=每策略一条复验进度，票04 透传；其余生命周期面）。 */
    public static final class GuardianRunEvents {
        public static final String QUEUED = "queued";
        public static final String RUNNING = "running";
        public static final String CANCELLING = "cancelling";
        public static final String PROGRESS = "progress";

        private GuardianRunEvents() {
        }
    }

    /** 单个守护 run 的内存态（终态幂等首写胜）。 */
    public static final class GuardianRun {
        private final String runId;
        private final long userId;
        private final String source;
        private final String signature;
        private final String requestJson;
        private final long createdAt = System.currentTimeMillis();
        private final List<RunEvent> events = new ArrayList<>();
        private volatile String status = GuardianRunEvents.QUEUED;
        private volatile long startedAt;
        private volatile boolean done;
        private volatile String terminalStatus;
        private volatile JsonNode summary;
        private volatile String error;
        private volatile long finishTs;
        private volatile boolean cancelRequested;
        private long eventSeq;

        GuardianRun(String runId, long userId, String source, String signature,
                    String requestJson) {
            this.runId = runId;
            this.userId = userId;
            this.source = source;
            this.signature = signature;
            this.requestJson = requestJson;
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

        public long createdAt() {
            return createdAt;
        }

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

        public String error() {
            return error;
        }

        public long finishTimestamp() {
            return finishTs;
        }

        /** 协作取消标志（复验编排策略边界检查；cancelling 态即视为已请求）。 */
        public boolean cancelRequested() {
            return cancelRequested || GuardianRunEvents.CANCELLING.equals(status);
        }

        public List<RunEvent> eventHistory() {
            synchronized (this) {
                return new ArrayList<>(events);
            }
        }
    }
}
