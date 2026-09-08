package com.cosine.stock.app.track;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.TrackErrors;
import com.cosine.stock.infrastructure.storage.track.TrackRepository;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.DailyRunRow;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.SignalRow;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.TrackRegistrationRow;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 注册跟踪观测查询用例（票 M4-09，供票10 观察扩展页三视图）：
 * 净值序列（track_daily_runs.equity）/ 当前持仓（最新一日 positions）/ 信号流水
 * （track_signals）。
 *
 * <p>用户隔离：路径定位先经 {@code find(userId, id)} 谓词——跨用户 id 不可见
 * （400 TRACK-006，与 CRUD 同款契约）；查询区间 [from,to] 闭区间可选，
 * from &gt; to → 400 TRACK-008。
 */
@Component
public class TrackObserveQryExe {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<Map<String, Object>>> LIST = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    /** 信号流水默认与硬上限（防全量拉取放大响应）。 */
    public static final int DEFAULT_SIGNAL_LIMIT = 200;
    static final int MAX_SIGNAL_LIMIT = 1000;

    private final TrackRepository repository;

    public TrackObserveQryExe(TrackRepository repository) {
        this.repository = repository;
    }

    /** 净值序列（升序；点形状 = 引擎 EquityPoint：date/value/cash/positions/exposure）。 */
    public Map<String, Object> equityCurve(long userId, long registrationId,
                                           LocalDate from, LocalDate to) {
        owned(userId, registrationId);
        requireRange(from, to);
        List<Map<String, Object>> points = repository
                .runs(registrationId, from, to).stream()
                .map(TrackObserveQryExe::equityPoint)
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("registration_id", registrationId);
        out.put("points", points);
        return out;
    }

    /** 当前持仓 = 最新一日记账的 positions jsonb（无记账 → 空态，不造数）。 */
    public Map<String, Object> positions(long userId, long registrationId) {
        owned(userId, registrationId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("registration_id", registrationId);
        out.put("as_of", null);
        out.put("positions", List.of());
        out.put("equity", null);
        out.put("positions_count", 0);
        return repository.latestRun(registrationId)
                .map(latest -> {
                    Map<String, Object> equity = mapOf(latest.equityJson());
                    out.put("as_of", latest.tradeDate().toString());
                    out.put("equity", equity);
                    out.put("positions_count", equity.get("positions"));
                    try {
                        out.put("positions", JSON.readValue(latest.positionsJson(), LIST));
                    } catch (Exception e) {
                        throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                                "注册 " + registrationId + " 持仓快照损坏: " + e.getMessage());
                    }
                    return out;
                })
                .orElse(out);
    }

    /** 信号流水（日期倒序，limit 截断；行形状 = track_signals 全键）。 */
    public Map<String, Object> signals(long userId, long registrationId,
                                       LocalDate from, LocalDate to, Integer limit) {
        owned(userId, registrationId);
        requireRange(from, to);
        int bounded = limit == null ? DEFAULT_SIGNAL_LIMIT : limit;
        if (bounded < 1 || bounded > MAX_SIGNAL_LIMIT) {
            throw new BizException(TrackErrors.QUERY_INVALID,
                    "limit 越界 (1-" + MAX_SIGNAL_LIMIT + "): " + bounded);
        }
        List<Map<String, Object>> rows = repository
                .signals(registrationId, from, to, bounded).stream()
                .map(TrackObserveQryExe::signalRow)
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("registration_id", registrationId);
        out.put("signals", rows);
        return out;
    }

    // ─────────────────────────────────────────────── 内部

    private TrackRegistrationRow owned(long userId, long registrationId) {
        return repository.find(userId, registrationId)
                .orElseThrow(() -> TrackErrors.registrationNotFound(registrationId));
    }

    private static void requireRange(LocalDate from, LocalDate to) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new BizException(TrackErrors.QUERY_INVALID,
                    "查询区间非法 (from > to): " + from + " > " + to);
        }
    }

    private static Map<String, Object> equityPoint(DailyRunRow run) {
        Map<String, Object> point = mapOf(run.equityJson());
        point.put("date", run.tradeDate().toString());
        return point;
    }

    private static Map<String, Object> signalRow(SignalRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        out.put("registration_id", row.registrationId());
        out.put("trade_date", row.tradeDate().toString());
        out.put("symbol", row.symbol());
        out.put("direction", row.direction());
        out.put("detail", mapOf(row.detailJson()));
        return out;
    }

    private static Map<String, Object> mapOf(String json) {
        try {
            return JSON.readValue(json, MAP);
        } catch (Exception e) {
            throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                    "记账 jsonb 损坏: " + e.getMessage());
        }
    }
}
