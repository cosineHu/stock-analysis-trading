package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.BacktestErrors;

import jakarta.annotation.PreDestroy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 回测任务注册表（移植 TSP api/backtest.py {@code _BacktestJob}/_running_jobs 内存态
 * 任务面，票 M4-03）：
 *
 * <ul>
 *   <li><b>job key</b> = 全参数摘要 md5 前 12 位（TSP _make_job_key 同长同域），
 *       <b>前置 user 维度</b>——跨用户 cancel/取结果天然拒绝（同参数不同用户是不同任务）；
 *       key 本身也含 user，断线重连凭同参同用户才命中；</li>
 *   <li><b>内存态、不落盘</b>：一次性回测结果不落盘（TSP 同语义）；完成后 TTL
 *       {@value #TTL_MILLIS} 毫秒自动清理（懒清理 + 定时清扫双保险）；</li>
 *   <li><b>progress 历史/结果/错误留存</b>：progress 追加式历史（新连接从游标 0 回放，
 *       多连接互不干扰）；done/error 终态留存供断线重连拿最终结果；</li>
 *   <li><b>可中断</b>：cancel 置中断位（{@link AtomicBoolean}），引擎循环在检查点
 *       查询（portfolio 每 20 交易日 / independent 每候选）；断连<b>不</b>取消任务
 *       （仅显式 cancel 生效，TSP 同语义）。</li>
 * </ul>
 *
 * <p>并发模型：注册表状态（jobs 表 + 每任务 progress 历史引用）由内部锁守护；
 * 引擎写入 progress 经任务的同步队列，读侧（SSE pump）持游标增量读取。
 * 生命周期：定时清扫（自管线程，PipelineScheduler 惯例）+ 读写路径懒清理，均幂等。
 */
@Component
public class BacktestJobRegistry {

    private static final Logger log = LoggerFactory.getLogger(BacktestJobRegistry.class);

    /** 完成后留存时长（TSP _JOB_TTL = 300s 同值）。 */
    public static final long TTL_MILLIS = 300_000L;

    /** 运行中任务全局上限（TSP _MAX_ACTIVE_JOBS = 32 同值；超出拒绝新任务）。 */
    public static final int MAX_ACTIVE_JOBS = 32;
    /** 已完成任务留存上限（TSP _MAX_FINISHED_JOBS = 16 同值；超出按完成时间淘汰最旧）。 */
    public static final int MAX_FINISHED_JOBS = 16;

    /** 日K数据世代来源（TSP _daily_data_revisions 对偶；null = 不启用世代失效）。 */
    public interface RevisionSource {
        Map<String, String> revisions();
    }

    /** 等待队列已满（TSP WorkBusyError 对偶；QUOTA_EXCEEDED 码 → 全局 429）。 */
    public static final class WorkBusyException
            extends BizException {
        public WorkBusyException(String message) {
            super(BacktestErrors.QUOTA_EXCEEDED, message);
        }
    }

    /** 单条 SSE progress 事件（引擎 ProgressListener 的载体）。 */
    public record Progress(int day, int total, String date, double equity) {
    }

    /** 单个回测任务的内存态（TSP _BacktestJob 对偶 + user 维度）。 */
    public static final class Job {
        private final String key;
        private final String user;
        private final Map<String, String> revisions;
        private final long createdAt = System.currentTimeMillis();
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final Deque<Progress> progress = new ArrayDeque<>();
        private volatile Object result;
        private volatile String error;
        private volatile boolean done;
        private volatile long finishTs;

        Job(String key, String user, Map<String, String> revisions) {
            this.key = key;
            this.user = user;
            this.revisions = revisions == null ? Map.of() : Map.copyOf(revisions);
        }

        /** 创建时日K数据世代戳（TSP job.daily_data_revisions；空表 = 未启用）。 */
        public Map<String, String> revisions() {
            return revisions;
        }

        public String key() {
            return key;
        }

        /** 归属用户（job key 的 user 维度；跨用户操作在 registry 门禁拒绝）。 */
        public String user() {
            return user;
        }

        public boolean cancelled() {
            return cancelled.get();
        }

        /** 置中断位（引擎下一检查点退出；幂等）。 */
        public boolean cancel() {
            return cancelled.compareAndSet(false, true);
        }

        public boolean done() {
            return done;
        }

        public String error() {
            return error;
        }

        public Object result() {
            return result;
        }

        /** progress 历史快照（回放序 = 产生序）。 */
        public synchronized List<Progress> progressSnapshot() {
            return new ArrayList<>(progress);
        }

        /** 引擎进度回调（追加历史）。 */
        synchronized void addProgress(Progress point) {
            progress.addLast(point);
        }

        /** 终态发布（结果或错误；幂等——首写胜）。 */
        synchronized void complete(Object resultPayload, String errorMessage) {
            complete(resultPayload, errorMessage, null);
        }

        /**
         * 终态发布（换代失效语义，TSP _finish_job 同款）：执行期间日K数据被修正
         * （当前世代 ≠ 创建时世代）→ 结果作废置错误，强制客户端重跑。
         */
        synchronized void complete(Object resultPayload, String errorMessage,
                                   Map<String, String> currentRevisions) {
            if (done) {
                return;
            }
            if (resultPayload != null && currentRevisions != null
                    && !currentRevisions.equals(revisions)) {
                resultPayload = null;
                errorMessage = "日K数据已修正, 请重新运行计算";
            }
            this.result = resultPayload;
            this.error = errorMessage;
            this.done = true;
            this.finishTs = System.currentTimeMillis();
        }

        boolean expired(long now) {
            return done && now - finishTs > TTL_MILLIS;
        }

        /** 换代过期（TSP _cleanup_stale_jobs 同款：世代戳不匹配即清，不等 TTL）。 */
        boolean generationStale(Map<String, String> current) {
            return done && current != null && !current.equals(revisions);
        }
    }

    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private ScheduledExecutorService sweeper;
    private final RevisionSource revisionSource;

    /** 生产构造（世代失效启用）。 */
    @Autowired
    public BacktestJobRegistry(RevisionSource revisionSource) {
        this.revisionSource = revisionSource;
        startSweeper();
    }

    /** 测试构造（无世代来源——世代失效语义关闭，TTL 行为不变）。 */
    public BacktestJobRegistry() {
        this.revisionSource = null;
        startSweeper();
    }

    private void startSweeper() {
        // 自管清扫线程（PipelineScheduler 惯例：不依赖全局 @EnableScheduling）
        this.sweeper = createSweeper();
        // scheduleWithFixedDelay 任务抛异常会永久抑制后续执行——清扫失败必须吞掉留痕
        this.sweeper.scheduleWithFixedDelay(() -> {
            try {
                sweep();
            } catch (RuntimeException | Error e) {
                log.warn("backtest job sweep failed", e);
            }
        }, 60, 60, TimeUnit.SECONDS);
    }

    private static ScheduledExecutorService createSweeper() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "backtest-job-sweeper");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 全参数摘要 → job key（user 维度前置）。canonical 串由调用方按 TSP
     * _make_job_key 字段序拼装（{@link BacktestRequests#canonicalKeyPayload}）。
     */
    public static String jobKey(String user, String canonicalPayload) {
        String raw = user + "|" + canonicalPayload;
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] digest = md5.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {   // md5 前 12 个 hex 字符（TSP [:12] 同长）
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    /** 当前日K数据世代戳（未启用世代来源 → null；job 创建/完成时对账用）。 */
    public synchronized Map<String, String> currentRevisions() {
        return revisionSource == null ? null : revisionSource.revisions();
    }

    /** 查找任务（不创建；跨用户由 key 的 user 维度天然隔离）。 */
    public synchronized Job find(String key) {
        evictExpired();
        return jobs.get(key);
    }

    /** getOrCreate 产物：job + 本调用是否为创建者（创建者负责启动执行）。 */
    public record Entry(Job job, boolean created) {
    }

    /** 查找或创建（新任务 {@code created=true} 供调用方启动执行；TSP 获取或创建段同语义）。 */
    public synchronized Entry getOrCreateEntry(String key, String user) {
        return getOrCreateEntry(key, user, false);
    }

    /**
     * 查找或创建（{@code force} 强制重跑语义，TSP _acquire_or_evict_job 对偶）：
     * 同 key 已完成任务直接丢弃重建，不回放旧结果/旧报错；运行中任务仍允许订阅
     * （重连/取消按同 key 对齐）。等待队列满（运行中 &ge; {@value #MAX_ACTIVE_JOBS}）
     * 抛 {@link WorkBusyException}。
     */
    public synchronized Entry getOrCreateEntry(String key, String user, boolean force) {
        evictExpired();
        Job existing = jobs.get(key);
        if (existing != null && force && existing.done()) {
            jobs.remove(key);
            existing = null;
        }
        if (existing != null) {
            return new Entry(existing, false);
        }
        int active = 0;
        for (Job job : jobs.values()) {
            if (!job.done()) {
                active++;
            }
        }
        if (active >= MAX_ACTIVE_JOBS) {
            throw new WorkBusyException("回测与优化等待队列已满，请稍后重试");
        }
        Job job = new Job(key, user,
                revisionSource == null ? null : revisionSource.revisions());
        jobs.put(key, job);
        return new Entry(job, true);
    }

    /**
     * 取消任务：同用户且未完成 → 置中断位返回 true；任务不存在/已完成/他属
     * 一律 false（跨用户拒绝走「查无此任务」路径，不泄露存在性）。
     */
    public synchronized boolean cancel(String key, String user) {
        evictExpired();
        Job job = jobs.get(key);
        return job != null && job.user().equals(user) && !job.done() && job.cancel();
    }

    /**
     * 移除任务（配额拒绝等「创建未执行」路径回滚注册表用——已终态化后调用，
     * 让同参立即重试可重建而非等 TTL；已订阅的跟随者持有 job 对象，可从终态拿错误）。
     */
    public synchronized void remove(String key) {
        jobs.remove(key);
    }

    /** 运行中任务数（配额并发闸消费）。 */
    public synchronized int runningOf(String user) {
        int count = 0;
        for (Job job : jobs.values()) {
            if (job.user().equals(user) && !job.done()) {
                count++;
            }
        }
        return count;
    }

    /** 注册表快照（/status 面板消费）。 */
    public synchronized int totalJobs() {
        evictExpired();
        return jobs.size();
    }

    /** 定时清扫（懒清理兜底；60s 周期与 TTL 量级匹配）。 */
    public void sweep() {
        // 与实例读写方法同锁（this）：jobs 是非线程安全 LinkedHashMap，双锁守护
        // 会与 removeIf 并发产生 CME/结构损坏（审查 B1/S1 修复）
        synchronized (this) {
            evictExpired();
        }
    }

    @PreDestroy
    public void shutdown() {
        sweeper.shutdownNow();
    }

    private void evictExpired() {
        long now = System.currentTimeMillis();
        Map<String, String> current = revisionSource == null ? null
                : revisionSource.revisions();
        jobs.values().removeIf(job -> job.expired(now) || job.generationStale(current));
        // 已完成任务留存上限（TSP _MAX_FINISHED_JOBS：按完成时间淘汰最旧）
        List<Job> finished = new ArrayList<>();
        for (Job job : jobs.values()) {
            if (job.done()) {
                finished.add(job);
            }
        }
        if (finished.size() > MAX_FINISHED_JOBS) {
            finished.sort((a, b) -> Long.compare(a.finishTs, b.finishTs));
            for (int i = 0; i < finished.size() - MAX_FINISHED_JOBS; i++) {
                jobs.remove(finished.get(i).key);
            }
        }
    }
}
