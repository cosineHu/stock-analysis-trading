package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.track.TrackObserveQryExe;
import com.cosine.stock.app.track.TrackRegistrationExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.TrackErrors;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/**
 * 注册跟踪端点族（票 M4-09，workbench 风格 COLA Response / ADR-0006——本仓新增
 * 语义无 TSP 契约约束）。注册跟踪（CONTEXT.md：记账非告警）的注册 CRUD +
 * 观测查询（供票10 策略观察扩展页三视图）：
 * <pre>
 * POST   /api/track/registrations                        体 {strategy_ref, entry_strategies?,
 *                                                        exit_strategies?, params?, matcher?,
 *                                                        symbols?, start_date?} → 注册 VO
 * GET    /api/track/registrations                        → {..list..}（仅本人，id 升序）
 * GET    /api/track/registrations/{id}                   → 注册 VO
 * POST   /api/track/registrations/{id}/pause             → 注册 VO（PAUSED，停跑）
 * POST   /api/track/registrations/{id}/resume            → 注册 VO（ACTIVE）
 * DELETE /api/track/registrations/{id}                   → 注销（级联删三表）
 * GET    /api/track/registrations/{id}/equity?from&to    → {registration_id, points[]}（升序）
 * GET    /api/track/registrations/{id}/positions         → {as_of, positions[], equity}
 * GET    /api/track/registrations/{id}/signals?from&to&limit → {registration_id, signals[]}
 * </pre>
 *
 * <p>鉴权走统一 Spring Security 会话链（未登录 401）；数据按当前登录用户隔离
 * （{@link UserContextResolver} 收敛，SQL 谓词携带 user_id——跨用户 id 不可见，
 * 400 TRACK-006）。执行侧（盘后回调增量记账）挂 PipelineCompletionListener，
 * 不设手动触发端点（重跑 = 盘后管道 rerun，幂等键 (registration_id, trade_date)）。
 */
@RestController
@RequestMapping("/api/track")
public class TrackController {

    private final TrackRegistrationExe registrationExe;
    private final TrackObserveQryExe observeQryExe;
    private final com.cosine.stock.app.track.StrategyDecayExe decayExe;
    private final UserContextResolver userContextResolver;

    public TrackController(TrackRegistrationExe registrationExe,
                           TrackObserveQryExe observeQryExe,
                           com.cosine.stock.app.track.StrategyDecayExe decayExe,
                           UserContextResolver userContextResolver) {
        this.registrationExe = registrationExe;
        this.observeQryExe = observeQryExe;
        this.decayExe = decayExe;
        this.userContextResolver = userContextResolver;
    }

    @PostMapping("/registrations")
    public SingleResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return SingleResponse.of(registrationExe.create(userContextResolver.currentUserId(), body));
    }

    @GetMapping("/registrations")
    public SingleResponse<List<Map<String, Object>>> list() {
        return SingleResponse.of(registrationExe.list(userContextResolver.currentUserId()));
    }

    @GetMapping("/registrations/{id}")
    public SingleResponse<Map<String, Object>> get(@PathVariable long id) {
        return SingleResponse.of(registrationExe.get(userContextResolver.currentUserId(), id));
    }

    @PostMapping("/registrations/{id}/pause")
    public SingleResponse<Map<String, Object>> pause(@PathVariable long id) {
        return SingleResponse.of(registrationExe.pause(userContextResolver.currentUserId(), id));
    }

    @PostMapping("/registrations/{id}/resume")
    public SingleResponse<Map<String, Object>> resume(@PathVariable long id) {
        return SingleResponse.of(registrationExe.resume(userContextResolver.currentUserId(), id));
    }

    @DeleteMapping("/registrations/{id}")
    public SingleResponse<Void> delete(@PathVariable long id) {
        registrationExe.delete(userContextResolver.currentUserId(), id);
        return SingleResponse.of(null);
    }

    @GetMapping("/registrations/{id}/equity")
    public SingleResponse<Map<String, Object>> equity(@PathVariable long id,
                                                      @RequestParam(required = false) String from,
                                                      @RequestParam(required = false) String to) {
        return SingleResponse.of(observeQryExe.equityCurve(userContextResolver.currentUserId(),
                id, date(from, "from"), date(to, "to")));
    }

    @GetMapping("/registrations/{id}/positions")
    public SingleResponse<Map<String, Object>> positions(@PathVariable long id) {
        return SingleResponse.of(observeQryExe.positions(userContextResolver.currentUserId(), id));
    }

    /** 单注册信号健康度（吸收改进项08 Decay 状态机：三阈值四态+降级链建议）。 */
    @GetMapping("/registrations/{id}/health")
    public SingleResponse<Map<String, Object>> health(@PathVariable long id) {
        Map<String, Object> health = decayExe.health(userContextResolver.currentUserId(), id);
        if (health == null) {
            throw new BizException(TrackErrors.REGISTRATION_NOT_FOUND, "注册不存在");
        }
        return SingleResponse.of(health);
    }

    /** 当前用户全部注册的健康度概览（观察页列表徽章面）。 */
    @GetMapping("/health")
    public SingleResponse<List<Map<String, Object>>> healthOverview() {
        return SingleResponse.of(decayExe.overview(userContextResolver.currentUserId()));
    }

    @GetMapping("/registrations/{id}/signals")
    public SingleResponse<Map<String, Object>> signals(@PathVariable long id,
                                                       @RequestParam(required = false) String from,
                                                       @RequestParam(required = false) String to,
                                                       @RequestParam(required = false) Integer limit) {
        return SingleResponse.of(observeQryExe.signals(userContextResolver.currentUserId(),
                id, date(from, "from"), date(to, "to"), limit));
    }

    /** 查询日期参数（ISO；空 = 不限；非法 400 TRACK-008 归一 GlobalExceptionHandler）。 */
    private static LocalDate date(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException e) {
            throw new BizException(TrackErrors.QUERY_INVALID,
                    field + " 非 ISO 日期: " + raw);
        }
    }
}
