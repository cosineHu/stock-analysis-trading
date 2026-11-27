package com.cosine.stock.app.factor;

import com.cosine.stock.infrastructure.storage.factor.ResearchCandidateRepository;
import com.cosine.stock.infrastructure.storage.factor.ResearchCandidateRepository.CandidateRow;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.stereotype.Component;

/**
 * 研究候选轻量存取（票 M4-07，TSP app/backtest/candidates.py CandidateStore +
 * api/backtest.py candidates CRUD 的 app 编排）：GET/POST/PATCH/DELETE。
 *
 * <p><b>校验/白名单</b>（candidates.py 逐条语义）：name ≤ 80 非空；source_id
 * ≤ 120 非空；config/metrics 按 kind 白名单校验——未知键 400「不允许的字段」、
 * metrics 仅标量（dict/list 400）、载荷 32KB 上限、非有限数值（NaN/Infinity）
 * 400「无法序列化」（写侧拒止而非静默剔除，candidates.py _validate_config/
 * _validate_metrics/_check_json_size 同语义，allow_nan=False 对齐）；每用户
 * ≤ 200 条。promote/publish 升格动作归 M4.5（spec Further Notes 裁量），本票
 * 不提供。
 *
 * <p><b>与 TSP 的偏差（声明）</b>：KeyError（不存在/跨用户）TSP 落 404
 * （api/backtest.py candidate_update/delete except KeyError → 404「候选方案
 * 不存在」）——本仓同映射 404 {detail}。
 */
@Component
public class CandidateExe {

    /** 业务失败（控制器映射 400/404）。 */
    public static class CandidateException extends RuntimeException {
        private final int status;

        public CandidateException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /** config 白名单（candidates.py _CONFIG_FIELDS；mining 溯源字段归 M4.5 不收）。 */
    private static final Set<String> FACTOR_CONFIG_FIELDS = Set.of(
            "factor_name", "symbols", "start", "end", "n_groups", "rebalance", "weight",
            "fees_pct", "slippage_bps", "asset_type");
    private static final Set<String> STRATEGY_CONFIG_FIELDS = Set.of(
            "strategy_id", "symbols", "start", "end", "params", "overrides", "matching",
            "entry_fill", "exit_fill", "fees_pct", "commission_pct", "stamp_tax_pct",
            "slippage_bps", "max_positions", "max_exposure_pct", "initial_capital",
            "position_sizing", "position_policy", "position_policy_params", "mode", "holding_days", "asset_type", "minute_fill",
            "regime_filter", "factor_names", "directions", "weights");

    /** metrics 白名单（candidates.py _METRIC_FIELDS；仅标量值）。 */
    private static final Set<String> FACTOR_METRIC_FIELDS = Set.of(
            "ic_mean", "ic_std", "ir", "ic_win_rate", "long_short_return",
            "long_short_max_drawdown", "n_symbols", "n_dates", "elapsed_ms");
    private static final Set<String> STRATEGY_METRIC_FIELDS = Set.of(
            "total_return", "annual_return", "max_drawdown", "sharpe", "sortino", "win_rate",
            "n_trades", "profit_factor", "avg_return", "median_return", "elapsed_ms");

    /** 载荷字节上限（candidates.py MAX_PAYLOAD_BYTES）。 */
    private static final int MAX_PAYLOAD_BYTES = 32 * 1024;

    private final ResearchCandidateRepository repository;

    public CandidateExe(ResearchCandidateRepository repository) {
        this.repository = repository;
    }

    /** 候选响应形状（TSP ResearchCandidate：item dict 键序对齐）。 */
    public static Map<String, Object> toPayload(CandidateRow row) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", row.id());
        item.put("kind", row.kind());
        item.put("name", row.name());
        item.put("source_id", row.sourceId());
        item.put("config", row.configJson() == null ? Map.of() : CandidateJson.read(row.configJson()));
        item.put("metrics", row.metricsJson() == null ? Map.of() : CandidateJson.read(row.metricsJson()));
        item.put("data_as_of", row.dataAsOf() == null ? null : row.dataAsOf().toString());
        item.put("status", row.status());
        item.put("created_at", row.createdAt() == null ? null : row.createdAt().toString());
        item.put("updated_at", row.updatedAt() == null ? null : row.updatedAt().toString());
        return item;
    }

    public List<Map<String, Object>> list(long userId) {
        return repository.list(userId).stream().map(CandidateExe::toPayload).toList();
    }

    public Map<String, Object> create(long userId, Object kind, Object name, Object sourceId,
                                      Map<String, Object> config, Map<String, Object> metrics,
                                      Object dataAsOf, Object status) {
        String kindStr = requireKind(kind);
        String nameStr = requireName(name);
        String sourceStr = requireSourceId(sourceId);
        String configJson = CandidateJson.write(validatedConfig(kindStr, config));
        String metricsJson = CandidateJson.write(validatedMetrics(kindStr, metrics));
        if (repository.count(userId) >= ResearchCandidateRepository.MAX_CANDIDATES) {
            throw new CandidateException(400,
                    "候选方案最多保存 " + ResearchCandidateRepository.MAX_CANDIDATES + " 个");
        }
        LocalDate asOf = parseDate(dataAsOf);
        String statusStr = status == null ? "pending" : requireStatus(status);
        String id = repository.insert(userId, kindStr, nameStr, sourceStr, configJson,
                metricsJson, asOf, statusStr);
        return toPayload(repository.find(userId, id)
                .orElseThrow(() -> new CandidateException(500, "候选写入后不可读")));
    }

    public Map<String, Object> update(long userId, String id, Object name, Object status) {
        if (name == null && status == null) {
            // TSP api/backtest.py candidate_update：双缺省 400「至少提供一个需要更新的字段」
            throw new CandidateException(400, "至少提供一个需要更新的字段");
        }
        String nameStr = name == null ? null : requireName(name);
        String statusStr = status == null ? null : requireStatus(status);
        boolean updated = repository.update(userId, id, nameStr, statusStr);
        if (!updated) {
            throw new CandidateException(404, "候选不存在: " + id);
        }
        return toPayload(repository.find(userId, id)
                .orElseThrow(() -> new CandidateException(500, "候选更新后不可读")));
    }

    public void delete(long userId, String id) {
        if (!repository.delete(userId, id)) {
            throw new CandidateException(404, "候选不存在: " + id);
        }
    }

    // ── 校验 ─────────────────────────────────────────────────────────────

    private static String requireKind(Object kind) {
        if ("factor".equals(kind) || "strategy".equals(kind)) {
            return String.valueOf(kind);
        }
        throw new CandidateException(400, "kind 必须是 factor|strategy");
    }

    private static String requireName(Object name) {
        String value = name == null ? "" : String.valueOf(name).strip();
        if (value.isEmpty() || value.length() > 80) {
            throw new CandidateException(400, "候选名称不能为空且不能超过 80 个字符");
        }
        return value;
    }

    private static String requireSourceId(Object sourceId) {
        String value = sourceId == null ? "" : String.valueOf(sourceId).strip();
        if (value.isEmpty() || value.length() > 120) {
            throw new CandidateException(400, "候选来源标识不能为空且不能超过 120 个字符");
        }
        return value;
    }

    private static String requireStatus(Object status) {
        if ("pending".equals(status) || "validated".equals(status) || "rejected".equals(status)) {
            return String.valueOf(status);
        }
        throw new CandidateException(400, "status 必须是 pending|validated|rejected");
    }

    private static LocalDate parseDate(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(String.valueOf(value));
        } catch (DateTimeParseException e) {
            throw new CandidateException(400, "data_as_of 必须为 ISO 日期 (yyyy-MM-dd)");
        }
    }

    /**
     * config 白名单校验（candidates.py _validate_config：未知键 400 + 32KB 上限；
     * null 入参 = 空 config）。
     */
    private static Map<String, Object> validatedConfig(String kind, Map<String, Object> config) {
        if (config == null) {
            return Map.of();
        }
        Set<String> allowed = "factor".equals(kind) ? FACTOR_CONFIG_FIELDS : STRATEGY_CONFIG_FIELDS;
        Set<String> unknown = new TreeSet<>();
        for (String key : config.keySet()) {
            if (!allowed.contains(key)) {
                unknown.add(key);
            }
        }
        if (!unknown.isEmpty()) {
            throw new CandidateException(400,
                    "候选配置包含不允许的字段: " + String.join(", ", unknown));
        }
        checkJsonSize(config);
        return config;
    }

    /**
     * metrics 白名单校验（candidates.py _validate_metrics：未知键 400、dict/list
     * 值 400「只允许保存标量摘要」、32KB 上限；null 入参 = 空 metrics）。
     */
    private static Map<String, Object> validatedMetrics(String kind, Map<String, Object> metrics) {
        if (metrics == null) {
            return Map.of();
        }
        Set<String> allowed = "factor".equals(kind) ? FACTOR_METRIC_FIELDS : STRATEGY_METRIC_FIELDS;
        Set<String> unknown = new TreeSet<>();
        for (String key : metrics.keySet()) {
            if (!allowed.contains(key)) {
                unknown.add(key);
            }
        }
        if (!unknown.isEmpty()) {
            throw new CandidateException(400,
                    "候选指标包含不允许的字段: " + String.join(", ", unknown));
        }
        for (Object value : metrics.values()) {
            if (value instanceof Map || value instanceof List) {
                throw new CandidateException(400, "候选指标只允许保存标量摘要");
            }
        }
        checkJsonSize(metrics);
        return metrics;
    }

    /**
     * 载荷校验（candidates.py _check_json_size 同语义）：非有限数值（NaN/Infinity
     * ——jsonb 写入 500 的教训，allow_nan=False 对齐）400「无法序列化」；超 32KB 400。
     */
    private static void checkJsonSize(Map<String, Object> value) {
        for (Object v : value.values()) {
            if (v instanceof Double d && !Double.isFinite(d)
                    || v instanceof Float f && !Float.isFinite(f)) {
                throw new CandidateException(400, "候选内容无法序列化");
            }
        }
        String payload = CandidateJson.write(value);
        if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            throw new CandidateException(400, "候选内容超过 32KB 限制");
        }
    }
}
