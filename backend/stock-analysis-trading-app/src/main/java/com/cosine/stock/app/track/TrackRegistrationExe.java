package com.cosine.stock.app.track;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.TrackErrors;
import com.cosine.stock.domain.backtest.MatcherConfig;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.storage.track.TrackRepository;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.TrackRegistrationRow;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 注册跟踪 CRUD 用例（票 M4-09）：注册（创建含参数快照 fail-closed 校验）、
 * 列表/详情、启停（pause/resume，幂等同态）、注销（级联删三表）。
 *
 * <p>校验序（{@link TrackParams#parse}）：normalize（补缺省）→ validate
 * （策略 id 存在性 / params 对 schema / matcher 白名单 / 日期形态），任一不过
 * 400——fail-closed，不补默认值冒充（快照写库前整体校验，落库即合法）。
 *
 * <p>资源防护：per-user 注册数上限（app.track.max-registrations-per-user，默认
 * 20）——每条 ACTIVE 注册 = 盘后回调一次全区间模拟，上限防止单用户放大回调负载
 * （MonitorRuleExe max-rules-per-user 同款二次防护）；仅新建计数，注销即释放。
 *
 * <p>用户隔离：全部读写经 userId 谓词收敛（controller 以 UserContextResolver
 * 供 id）；路径定位不存在（含跨用户 id）一律 400 TRACK-006（MonitorErrors
 * MONITOR-010 同款契约）。
 */
@Component
public class TrackRegistrationExe {

    /** 每用户注册数上限默认值（回调负载上界防护）。 */
    public static final int DEFAULT_MAX_REGISTRATIONS_PER_USER = 20;

    /** 参数快照体积护栏（单条 ≤ 64KB，RULE_TOO_LARGE 同款）。 */
    static final int MAX_SNAPSHOT_BYTES = 64 * 1024;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private final TrackRepository repository;
    private final StrategyRegistry strategyRegistry;
    private final int maxPerUser;

    public TrackRegistrationExe(TrackRepository repository,
                                StrategyRegistry strategyRegistry,
                                @Value("${app.track.max-registrations-per-user:"
                                        + DEFAULT_MAX_REGISTRATIONS_PER_USER + "}") int maxPerUser) {
        this.repository = repository;
        this.strategyRegistry = strategyRegistry;
        this.maxPerUser = Math.max(1, maxPerUser);
    }

    /** 创建注册（status=ACTIVE）：参数快照整体校验后落库，返回 VO。 */
    public Map<String, Object> create(long userId, Map<String, Object> body) {
        long count = repository.count(userId);
        if (count >= maxPerUser) {
            throw new BizException(TrackErrors.REGISTRATION_LIMIT_EXCEEDED,
                    "跟踪注册数已达上限 " + maxPerUser + "（注销不再关注的策略后重试）");
        }
        TrackParams params = TrackParams.parse(body, strategyRegistry,
                text(body.get("strategy_ref")));
        String snapshot = snapshotJson(params, text(body.get("strategy_ref")));
        long id = repository.insert(userId, text(body.get("strategy_ref")), snapshot);
        return vo(repository.find(userId, id).orElseThrow());
    }

    /** 本人注册列表（id 升序 = 创建序）。 */
    public List<Map<String, Object>> list(long userId) {
        return repository.list(userId).stream().map(TrackRegistrationExe::vo).toList();
    }

    /** 本人单条注册（跨用户/不存在 → 400 TRACK-006）。 */
    public Map<String, Object> get(long userId, long id) {
        return vo(find(userId, id));
    }

    /** 暂停（停跑；幂等同态）。 */
    public Map<String, Object> pause(long userId, long id) {
        return transition(userId, id, "PAUSED");
    }

    /** 恢复（幂等同态）。 */
    public Map<String, Object> resume(long userId, long id) {
        return transition(userId, id, "ACTIVE");
    }

    /** 注销（级联删三表；跨用户/不存在 → 400 TRACK-006）。 */
    public void delete(long userId, long id) {
        find(userId, id);
        repository.delete(userId, id);
    }

    // ─────────────────────────────────────────────── 内部

    private Map<String, Object> transition(long userId, long id, String status) {
        TrackRegistrationRow row = find(userId, id);
        if (!row.status().equals(status)) {
            if (repository.updateStatus(userId, id, status) == 0) {
                throw TrackErrors.registrationNotFound(id);
            }
        }
        return vo(repository.find(userId, id).orElseThrow());
    }

    private TrackRegistrationRow find(long userId, long id) {
        return repository.find(userId, id).orElseThrow(() -> TrackErrors.registrationNotFound(id));
    }

    /**
     * 快照序列化：解析结果反解为稳定形状（白名单字段，未知键在 parse 已拒）。
     * strategy_ref 冗余入快照（列值为此份的拷贝来源，TrackRunExe 以列值覆盖传参）。
     */
    private static String snapshotJson(TrackParams params, String strategyRef) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("strategy_ref", strategyRef);
        snapshot.put("entry_strategies", params.entryStrategies());
        snapshot.put("exit_strategies", params.exitStrategies());
        snapshot.put("params", params.rawParams());
        snapshot.put("symbols", params.symbols());
        if (params.startDate() != null) {
            snapshot.put("start_date", params.startDate().toString());
        }
        MatcherJson.write(snapshot, params.matcher());
        try {
            String json = JSON.writeValueAsString(snapshot);
            if (json.length() > MAX_SNAPSHOT_BYTES) {
                throw new BizException(TrackErrors.SNAPSHOT_TOO_LARGE,
                        "参数快照超体积护栏 (" + MAX_SNAPSHOT_BYTES + "B)");
            }
            return json;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                    "参数快照序列化失败: " + e.getMessage());
        }
    }

    /**
     * 注册 VO（params 快照整体回吐——读侧整体解析不经列拆解，monitor_rules 同款）。
     * 快照损坏（外部脏写）不拖垮列表：params 置 null + params_broken 标记
     * （降级点亮姿态：如实呈现不冒充；执行面 parse 仍 fail-closed 拒绝）。
     */
    static Map<String, Object> vo(TrackRegistrationRow row) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", row.id());
        vo.put("user_id", row.userId());
        vo.put("strategy_ref", row.strategyRef());
        vo.put("status", row.status());
        vo.put("created_at", row.createdAt().toString());
        vo.put("updated_at", row.updatedAt().toString());
        try {
            vo.put("params", JSON.readValue(row.paramsJson(), MAP));
        } catch (Exception e) {
            vo.put("params", null);
            vo.put("params_broken", true);
        }
        return vo;
    }

    private static String text(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    /** matcher 序列化（parse 白名单的镜像，声明性命名空间收纳）。 */
    private static final class MatcherJson {

        static void write(Map<String, Object> snapshot, MatcherConfig m) {
            Map<String, Object> matcher = new LinkedHashMap<>();
            matcher.put("matching", m.matching().name());
            matcher.put("entry_fill", m.entryFill().name());
            matcher.put("exit_fill", m.exitFill().name());
            matcher.put("fees_pct", m.feesPct());
            matcher.put("commission_pct", m.commissionPct());
            matcher.put("stamp_tax_pct", m.stampTaxPct());
            matcher.put("slippage_bps", m.slippageBps());
            matcher.put("stop_loss_pct", m.stopLossPct());
            matcher.put("take_profit_pct", m.takeProfitPct());
            matcher.put("trailing_stop_pct", m.trailingStopPct());
            if (m.trailingTakeProfitActivatePct() != null || m.trailingTakeProfitDrawdownPct() != null) {
                matcher.put("trailing_take_profit", Map.of(
                        "activate_pct", m.trailingTakeProfitActivatePct(),
                        "drawdown_pct", m.trailingTakeProfitDrawdownPct()));
            }
            matcher.put("max_hold_days", m.maxHoldDays());
            matcher.put("max_positions", m.maxPositions());
            matcher.put("max_exposure_pct", m.maxExposurePct());
            matcher.put("score_min", m.scoreMin());
            matcher.put("score_max", m.scoreMax());
            matcher.put("initial_capital", m.initialCapital());
            matcher.put("position_sizing", m.positionSizing().name());
            snapshot.put("matcher", matcher);
        }
    }
}
