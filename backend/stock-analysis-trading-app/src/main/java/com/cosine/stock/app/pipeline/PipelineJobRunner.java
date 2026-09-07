package com.cosine.stock.app.pipeline;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 管道任务执行入口（票15）——幂等键 = 交易日 + 任务名（pipeline_jobs UNIQUE）。
 *
 * <ul>
 *   <li>非强制（调度路径）：当日已 SUCCEEDED → claim 拒绝返回 skipped（不重跑、
 *       不重复副作用）；FAILED/不存在 → 认领续跑；</li>
 *   <li>强制（admin rerun 端点）：无条件重置当日行为 RUNNING 重跑；</li>
 *   <li>失败捕获：步骤异常摘要写入 error_summary，job 记 FAILED，不抛出不崩进程；</li>
 *   <li>调度面无请求上下文，管道内借用第一个 ACTIVE ADMIN 身份执行
 *       （复权同步的用户密钥/设置链需要登录用户上下文）。</li>
 * </ul>
 */
@Component
public class PipelineJobRunner {

    private static final Logger log = LoggerFactory.getLogger(PipelineJobRunner.class);

    /** 单次运行结果（rerun 端点响应）。 */
    public record RunResult(String jobName, LocalDate tradeDate, String status,
                            Long durationMs, String errorSummary, boolean skipped) {
    }

    private final PipelineJobStore jobStore;
    private final UserRepository userRepository;
    private final Map<String, MarketPipeline> pipelines;
    private final Clock clock;
    /** 管道完成监听（票 M3-05：引擎挂 date 族盘后评估钩子；缺席 = 无监听）。 */
    private final java.util.Optional<PipelineCompletionListener> completionListener;

    public PipelineJobRunner(PipelineJobStore jobStore, UserRepository userRepository,
                             List<MarketPipeline> pipelineList, Clock clock) {
        this(jobStore, userRepository, pipelineList, clock, java.util.Optional.empty());
    }

    /** 完整装配（含管道完成监听；无监听者 = 既有形态）。 */
    @org.springframework.beans.factory.annotation.Autowired
    public PipelineJobRunner(PipelineJobStore jobStore, UserRepository userRepository,
                             List<MarketPipeline> pipelineList, Clock clock,
                             java.util.Optional<PipelineCompletionListener> completionListener) {
        this.jobStore = jobStore;
        this.userRepository = userRepository;
        this.pipelines = pipelineList.stream()
                .collect(Collectors.toMap(MarketPipeline::name, Function.identity()));
        this.clock = clock;
        this.completionListener = completionListener == null
                ? java.util.Optional.empty() : completionListener;
    }

    /** 执行管道任务（forced=true 为 admin 手动重跑；false 为调度幂等路径）。 */
    public RunResult run(String jobName, boolean forced) {
        MarketPipeline pipeline = pipelines.get(jobName);
        if (pipeline == null) {
            throw new BizException("PIPE-001", "未知管道任务: " + jobName
                    + "（可用: " + String.join("|", pipelines.keySet()) + "）");
        }
        LocalDate tradeDate = LocalDate.now(
                clock.withZone(MarketSessions.CN_TZ));   // 幂等键的交易日成分（北京时区）
        if (!jobStore.claim(jobName, tradeDate, forced)) {
            log.info("pipeline job {} on {} already SUCCEEDED today, skip (idempotent)",
                    jobName, tradeDate);
            return new RunResult(jobName, tradeDate, PipelineJobStore.STATUS_SUCCEEDED,
                    null, null, true);
        }
        long start = System.nanoTime();
        try {
            runAsSystemAdmin(pipeline);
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

    /** 完成回调（票 M3-05）：仅真实执行成功回调（skipped 幂等跳过不回调）；异常隔离。 */
    private void notifyCompletion(String jobName, LocalDate tradeDate) {
        completionListener.ifPresent(listener -> {
            try {
                listener.onPipelineSucceeded(jobName, tradeDate);
            } catch (RuntimeException e) {
                log.warn("pipeline completion listener failed (job result unaffected): {}",
                        e.getMessage());
            }
        });
    }

    /** 调度面借用第一个 ACTIVE ADMIN 身份（设置链/用户密钥依赖登录上下文）。 */
    private void runAsSystemAdmin(MarketPipeline pipeline) throws Exception {
        Authentication original = SecurityContextHolder.getContext().getAuthentication();
        List<UserEntity> admins = userRepository.findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE");
        if (admins.isEmpty()) {
            throw new IllegalStateException("no ACTIVE admin user available for pipeline execution");
        }
        String username = admins.get(0).getUsername();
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
