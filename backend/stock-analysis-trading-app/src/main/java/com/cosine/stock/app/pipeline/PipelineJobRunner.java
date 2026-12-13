package com.cosine.stock.app.pipeline;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * 管道任务执行入口（票15）——幂等键 = 交易日 + 任务名（pipeline_jobs UNIQUE）。
 *
 * <ul>
 *   <li>非强制（调度路径）：当日已 SUCCEEDED → claim 拒绝返回 skipped（不重跑、
 *       不重复副作用）；FAILED/不存在 → 认领续跑；</li>
 *   <li>强制（admin rerun 端点）：可重置终态，但不能抢占仍在执行的 RUNNING 任务；</li>
 *   <li>失败捕获：步骤异常摘要写入 error_summary，job 记 FAILED，不抛出不崩进程；</li>
 *   <li>调度面无请求上下文，管道内借用首个「真实」ACTIVE ADMIN 身份执行
 *       （V39 SYSTEM 哨兵 id=0 排除；复权同步的用户密钥/设置链需要登录用户
 *       上下文）；rerun 端点以调用管理员身份执行。</li>
 * </ul>
 */
@Component
public class PipelineJobRunner {

    private static final Logger log = LoggerFactory.getLogger(PipelineJobRunner.class);
    public static final Duration JOB_LEASE_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration HEARTBEAT_INTERVAL = PipelineJobStore.DEFAULT_HEARTBEAT_INTERVAL;

    /** 单次运行结果（rerun 端点响应）。 */
    public record RunResult(String jobName, LocalDate tradeDate, String status,
                            Long durationMs, String errorSummary, boolean skipped) {
    }

    private final PipelineJobStore jobStore;
    private final UserRepository userRepository;
    private final Map<String, MarketPipeline> pipelines;
    private final Clock clock;
    /**
     * 管道完成监听族（票 M3-05 接缝，票 M4-09 起 List 化——逐监听者通知的既述
     * 语义落地：监控引擎 + 注册跟踪回调并存）：缺席/空表 = 无监听。
     */
    private final List<PipelineCompletionListener> completionListeners;

    public PipelineJobRunner(PipelineJobStore jobStore, UserRepository userRepository,
                             List<MarketPipeline> pipelineList, Clock clock) {
        this(jobStore, userRepository, pipelineList, clock, List.of());
    }

    /** 完整装配（含管道完成监听族；无监听者 = 既有形态）。 */
    @Autowired
    public PipelineJobRunner(PipelineJobStore jobStore, UserRepository userRepository,
                             List<MarketPipeline> pipelineList, Clock clock,
                             List<PipelineCompletionListener> completionListeners) {
        this.jobStore = jobStore;
        this.userRepository = userRepository;
        this.pipelines = pipelineList.stream()
                .collect(Collectors.toMap(MarketPipeline::name, Function.identity()));
        this.clock = clock;
        this.completionListeners = completionListeners == null
                ? List.of() : List.copyOf(completionListeners);
    }

    /** 执行管道任务（forced=true 为 admin 手动重跑；false 为调度幂等路径）。 */
    public RunResult run(String jobName, boolean forced) {
        return run(jobName, forced, null);
    }

    /**
     * 执行管道任务，可指定执行身份（runAsUserId）。rerun 端点传调用管理员
     * （MarketIndicatorsExe 权重链按执行者即时解析——注释语义「rerun = 调用
     * 管理员」的代码落地）；null = 调度/工具面借用首真实 ACTIVE ADMIN。
     */
    public RunResult run(String jobName, boolean forced, Long runAsUserId) {
        MarketPipeline pipeline = pipelines.get(jobName);
        if (pipeline == null) {
            throw new BizException("PIPE-001", "未知管道任务: " + jobName
                    + "（可用: " + String.join("|", pipelines.keySet()) + "）");
        }
        LocalDate tradeDate = LocalDate.now(
                clock.withZone(MarketSessions.CN_TZ));   // 幂等键的交易日成分（北京时区）
        if (!jobStore.claim(jobName, tradeDate, forced)) {
            String existingStatus = jobStore.find(jobName, tradeDate)
                    .map(PipelineJobStore.PipelineJob::status)
                    .orElse(PipelineJobStore.STATUS_FAILED);
            log.info("pipeline job {} on {} is already {}, skip duplicate execution",
                    jobName, tradeDate, existingStatus);
            return new RunResult(jobName, tradeDate, existingStatus, null, null, true);
        }
        long start = System.nanoTime();
        try (PipelineJobStore.LeaseHeartbeat ignored =
                     jobStore.startHeartbeat(jobName, tradeDate, HEARTBEAT_INTERVAL)) {
            try {
                runAs(runAsUserId, pipeline);
                long durationMs = durationMs(start);
                jobStore.succeed(jobName, tradeDate, durationMs);
                notifyCompletion(jobName, tradeDate);
                log.info("pipeline job {} on {} SUCCEEDED in {}ms", jobName, tradeDate, durationMs);
                return new RunResult(jobName, tradeDate, PipelineJobStore.STATUS_SUCCEEDED,
                        durationMs, null, false);
            } catch (Exception e) {
                long durationMs = durationMs(start);
                String summary = truncate(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                jobStore.fail(jobName, tradeDate, durationMs, summary);
                log.warn("pipeline job {} on {} FAILED in {}ms: {}", jobName, tradeDate, durationMs, summary);
                return new RunResult(jobName, tradeDate, PipelineJobStore.STATUS_FAILED,
                        durationMs, summary, false);
            }
        }
    }

    /** 完成回调（票 M3-05）：仅真实执行成功回调（skipped 幂等跳过不回调）；逐监听者异常隔离。 */
    private void notifyCompletion(String jobName, LocalDate tradeDate) {
        for (PipelineCompletionListener listener : completionListeners) {
            try {
                listener.onPipelineSucceeded(jobName, tradeDate);
            } catch (RuntimeException e) {
                log.warn("pipeline completion listener {} failed (job result unaffected): {}",
                        listener.getClass().getSimpleName(), e.getMessage());
            }
        }
    }

    /**
     * 管道执行身份：rerun 传入调用者 id（设置链/权重链按调用管理员解析）；
     * null = 调度面借用首「真实」ACTIVE ADMIN（{@code firstRealActiveAdmin}，
     * V39 SYSTEM 哨兵 id=0 排除——借到哨兵等于配置链永远默认层）。
     */
    private void runAs(Long runAsUserId, MarketPipeline pipeline) throws Exception {
        Authentication original = SecurityContextHolder.getContext().getAuthentication();
        String username;
        if (runAsUserId != null) {
            UserEntity caller = userRepository.findById(runAsUserId)
                    .filter(u -> "ACTIVE".equals(u.getStatus()))
                    .orElseThrow(() -> new IllegalStateException(
                            "rerun caller missing or inactive in store: " + runAsUserId));
            username = caller.getUsername();
        } else {
            username = userRepository.firstRealActiveAdmin()
                    .orElseThrow(() -> new IllegalStateException(
                            "no ACTIVE admin user available for pipeline execution"))
                    .getUsername();
        }
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        try {
            pipeline.execute();
        } finally {
            if (original != null) {
                SecurityContextHolder.getContext().setAuthentication(original);
            } else {
                SecurityContextHolder.clearContext();
            }
        }
    }

    private static long durationMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static String truncate(String message) {
        return message.length() <= 500 ? message : message.substring(0, 500);
    }

    /** 供调度器判断当日是否已完成（已 SUCCEEDED 不重跑）。 */
    public Optional<PipelineJobStore.PipelineJob> findToday(String jobName, LocalDate tradeDate) {
        return jobStore.find(jobName, tradeDate);
    }
}
