package com.cosine.stock.app.backtest;

import com.cosine.stock.app.user.executor.UserContextResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 回测证据链（吸收改进项 07，VT agent/src/strategy_discovery/evidence_harness.py
 * 五道 hard gates + backtest/run_card.py run card 投影的本仓化）：
 *
 * <p>VT 语义：任务是否「结构健康」由有序门链 fail-closed 判定，<b>首败即停</b>——
 * ①exit-nonzero（失败终态；本仓 = Job.error 非 null）②metrics-missing（stats 缺失）
 * ③zero-trades（n_trades ≤ 0——VT 注释区分：此门审 ELIGIBILITY，证据充分性由
 * 上层闭回合数另审）④equity-empty（净值曲线缺/空）⑤equity-nan（净值含非有限值）。
 * run card：backtest 摘要 + config_hash（sha256 规范化 JSON，VT _json_hash 同构）+
 * 标量 metrics + 逐门结果。证据面只读不跑回测——任务不存在 404，不代跑。
 */
@Component
public class BacktestEvidenceExe {

    public static final String SCHEMA_VERSION = "0.1";

    static final String GATE_EXIT_NONZERO = "hard-gate:exit-nonzero";
    static final String GATE_METRICS_MISSING = "hard-gate:metrics-missing";
    static final String GATE_ZERO_TRADES = "hard-gate:zero-trades";
    static final String GATE_EQUITY_EMPTY = "hard-gate:equity-empty";
    static final String GATE_EQUITY_NAN = "hard-gate:equity-nan";

    private final BacktestJobRegistry registry;
    private final UserContextResolver users;

    public BacktestEvidenceExe(BacktestJobRegistry registry, UserContextResolver users) {
        this.registry = registry;
        this.users = users;
    }

    /**
     * 任务证据卡：job key 由同参 canonical 串定位（与 stream/cancel 同链，跨用户
     * 天然隔离）；任务不存在 → null（控制器归 404，不代跑）。
     */
    public Map<String, Object> evidence(BacktestRequests.StrategyParams params) {
        String user = users.currentUsername();
        String key = BacktestJobRegistry.jobKey(user,
                BacktestRequests.canonicalKeyPayload(params));
        BacktestJobRegistry.Job job = registry.find(key);
        if (job == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = job.done() && job.result() instanceof Map
                ? (Map<String, Object>) job.result() : null;
        return card(key, job, payload);
    }

    /** run card + 有序门链（首败即停；后续门记 skipped 不判定）。 */
    private Map<String, Object> card(String key, BacktestJobRegistry.Job job,
                                     Map<String, Object> payload) {
        List<Map<String, Object>> gates = new ArrayList<>();
        String failedGate = null;

        // ①exit-nonzero：失败终态（本仓无进程退出码，Job.error 即等价物；null payload
        // 也 fail 到此门——VT 缺 state.json fail-closed 同语义）
        failedGate = gate(gates, GATE_EXIT_NONZERO, job.error() == null && payload != null,
                job.error() == null ? null : job.error());
        if (failedGate == null && payload == null) {
            failedGate = gate(gates, GATE_EXIT_NONZERO, false, "任务无结果负载（运行中或异常终态）");
        }

        Map<String, Object> stats = payload == null
                ? null : asMap(payload.get("stats"));
        List<Map<String, Object>> equity = payload == null
                ? null : asRows(payload.get("equity_curve"));

        if (failedGate == null) {
            failedGate = gate(gates, GATE_METRICS_MISSING,
                    stats != null && !stats.isEmpty(), stats == null ? "stats 缺失" : null);
        }
        Object nTrades = stats == null ? null : stats.get("n_trades");
        if (failedGate == null) {
            boolean hasTrades = nTrades instanceof Number n && n.longValue() > 0;
            failedGate = gate(gates, GATE_ZERO_TRADES, hasTrades,
                    "n_trades=" + nTrades + "（≤0 或缺失）");
        }
        if (failedGate == null) {
            failedGate = gate(gates, GATE_EQUITY_EMPTY,
                    equity != null && !equity.isEmpty(), "净值曲线缺失或空");
        }
        if (failedGate == null) {
            String badPoint = null;
            for (Map<String, Object> point : equity) {
                Object v = point.get("value");
                if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue())) {
                    badPoint = String.valueOf(point.get("date"));
                    break;
                }
            }
            failedGate = gate(gates, GATE_EQUITY_NAN, badPoint == null,
                    badPoint == null ? null : "净值序列含非有限值于 " + badPoint);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema_version", SCHEMA_VERSION);
        out.put("job_key", key);
        out.put("run_id", payload == null ? null : payload.get("run_id"));
        out.put("generated_at", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        out.put("done", job.done());
        out.put("backtest", backtestSummary(payload));
        out.put("config_hash", configHash(payload));
        out.put("metrics", scalarMetrics(stats));
        Map<String, Object> validation = new LinkedHashMap<>();
        validation.put("gates", gates);
        validation.put("passed", failedGate == null);
        validation.put("failed_gate", failedGate);
        out.put("validation", validation);
        return out;
    }

    /** 有序单门判定：passed 落门行；失败返回 token（首败即停语义），通过返回 null。 */
    private static String gate(List<Map<String, Object>> gates, String token,
                               boolean passed, String detail) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("token", token);
        row.put("passed", passed);
        if (!passed && detail != null) {
            row.put("detail", detail);
        }
        gates.add(row);
        return passed ? null : token;
    }

    /** backtest 摘要（VT BACKTEST_SUMMARY_KEYS 的本仓字段对应）。 */
    private static Map<String, Object> backtestSummary(Map<String, Object> payload) {
        Map<String, Object> config = payload == null ? null : asMap(payload.get("config"));
        if (config == null || config.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        for (String k : List.of("strategy_id", "symbols", "start", "end",
                "initial_capital", "mode")) {
            if (config.containsKey(k)) {
                summary.put(k, config.get(k));
            }
        }
        return summary;
    }

    /** config_hash：规范化 JSON（键排序）→ sha256（VT _json_hash 同构）。 */
    static String configHash(Map<String, Object> payload) {
        Map<String, Object> config = payload == null ? null : asMap(payload.get("config"));
        if (config == null || config.isEmpty()) {
            return null;
        }
        try {
            ObjectMapper mapper =
                    new ObjectMapper();
            mapper.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS,
                    true);
            byte[] bytes = mapper.writeValueAsBytes(config);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;   // 序列化失败不阻断证据面（hash 缺失如实 null）
        }
    }

    /** 标量 metrics 投影（null 值剔除——VT _scalar_metrics 允许 null，本仓收紧为
     *  仅非空标量，未跑完任务的 null 墙不进卡面）。 */
    private static Map<String, Object> scalarMetrics(Map<String, Object> stats) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (stats == null) {
            return out;
        }
        for (String k : List.of("n_trades", "n_days", "win_rate", "profit_factor",
                "total_return", "annual_return", "max_drawdown", "sharpe", "sortino",
                "calmar", "final_equity", "initial_capital")) {
            Object v = stats.get(k);
            if (v != null) {
                out.put(k, v);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asRows(Object value) {
        if (!(value instanceof List<?> list)) {
            return null;
        }
        for (Object item : list) {
            if (!(item instanceof Map)) {
                return null;
            }
        }
        return (List<Map<String, Object>>) value;
    }
}
