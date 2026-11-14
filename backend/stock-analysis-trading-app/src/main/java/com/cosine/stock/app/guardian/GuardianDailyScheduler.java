package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.pipeline.PipelineCompletionListener;
import com.cosine.stock.client.exception.GuardianErrors;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 守护每日自动复验调度（票10；对偶上游 services/guardian_schedule.py +
 * daily_pipeline 挂点）：
 *
 * <ul>
 *   <li><b>触发</b>：盘后管道成功回调（{@link PipelineCompletionListener}——
 *       上游「挂在 daily_pipeline 成功之后，数据刚更新正是复验时机」同语义）；</li>
 *   <li><b>门序</b>：config 关闭 → disabled；北京时区 weekday>4（周末）→
 *       weekday_mismatch；claim id = {@code guardian-daily-{北京日期}} 已存在 →
 *       already_claimed（同日一次，重启/重复回调幂等吸收）；</li>
 *   <li><b>提交</b>：source=scheduled、strategy_ids=null（全部档案）、thresholds
 *       省略（取 config 缺省）；无请求上下文 → 借第一个 ACTIVE ADMIN
 *       （ReportScheduler.firstActiveAdminId 同款先例）；异常只记日志不抛
 *       （回调面约束）。</li>
 * </ul>
 *
 * <p>与上游的一处结构差异：上游 start(force=False) 的「同指纹 ACTIVE/SUCCESS
 * 复用」在本仓由 claim-id 存在性判定承载（同日同 run_id 即 already_claimed，
 * 指纹包含在 claim 语义内）——调度幂等面等价。
 */
@Component
public class GuardianDailyScheduler implements PipelineCompletionListener {

    private static final Logger log = LoggerFactory.getLogger(GuardianDailyScheduler.class);
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    private final GuardianRunExe runExe;
    private final GuardianRunRegistry registry;
    private final GuardianConfigExe config;
    private final UserRepository users;

    public GuardianDailyScheduler(GuardianRunExe runExe, GuardianRunRegistry registry,
                                  GuardianConfigExe config, UserRepository users) {
        this.runExe = runExe;
        this.registry = registry;
        this.config = config;
        this.users = users;
    }

    @Override
    public void onPipelineSucceeded(String jobName, LocalDate tradeDate) {
        try {
            runDailyGuardian();
        } catch (Exception e) {
            // 回调面：异常只记日志不抛（上游 lab_schedule.py:14-35 同语义）
            log.warn("daily guardian schedule failed: {}",
                    SafeEcho.sanitize(e.toString()));
        }
    }

    /** 每日守护复验入口（管道回调 + 未来手工触发共用；包内可测）。 */
    Map<String, Object> runDailyGuardian() {
        if (!config.load().scheduleEnabled()) {
            return Map.of("status", "disabled");
        }
        LocalDate beijingToday = LocalDate.now(BEIJING);
        if (beijingToday.getDayOfWeek().getValue() > 4) {
            return Map.of("status", "weekday_mismatch");
        }
        String claimId = "guardian-daily-" + beijingToday;
        if (registry.existsClaim(claimId)) {
            return Map.of("status", "already_claimed", "run_id", claimId);
        }
        long userId = firstActiveAdminId();
        if (userId < 0) {
            log.warn("daily guardian skipped: no ACTIVE admin user available to own the run");
            return Map.of("status", "no_admin");
        }
        Map<String, Object> request = new HashMap<>();
        request.put("strategy_ids", null);
        try {
            var run = runExe.submit(userId, request, "scheduled", claimId);
            log.info("daily guardian triggered: runId={} beijingDate={}", run.runId(), beijingToday);
            return Map.of("status", "triggered", "run_id", run.runId());
        } catch (BizException e) {
            if (GuardianErrors.ACTIVE_RUN_EXISTS.equals(e.getErrCode())) {
                // 单飞命中（上一日 run 未终态等）——当日目标已不可达，如实留痕
                return Map.of("status", "already_claimed", "run_id", claimId);
            }
            throw e;
        }
    }

    /** 第一个 ACTIVE ADMIN（调度面无请求上下文，run 归属借用——ReportScheduler 先例）。 */
    private long firstActiveAdminId() {
        return users.findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE").stream()
                .findFirst()
                .map(user -> user.getId())
                .orElse(-1L);
    }
}
