package com.cosine.stock.app.backtest;

import com.cosine.stock.infrastructure.storage.backtest.BacktestRunRepository;
import com.cosine.stock.infrastructure.storage.backtest.BacktestRunRepository.BacktestRunRow;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * 回测运行历史读面（M14-P2）：留痕表（V40 backtest_runs）的列表/详情投影 +
 * 世代对账。与 {@link BacktestJobExe#recordRun}（写侧）同域：写侧尽力而为
 * append-only，本面只读零写面。
 *
 * <p>世代诚实（{@link BacktestJobRegistry} 换代作废语义的对偶）：历史行不追溯
 * 作废——详情读时对账创建时日K世代戳与当前世代，不一致标 {@code data_stale}
 * =true（「指标为当时数据口径」）；任一侧缺失（无世代面/空戳/损坏 JSON）→
 * false 如实（无法判定不硬造）。
 *
 * <p>用户隔离：全部查询谓词携带 userId（registry 的 user 维度门禁同哲学），
 * 跨用户 run_key → null，不泄漏存在性。
 */
@Component
public class BacktestRunsExe {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    /** 列表 limit 钳制上下界（controller 参数校验共用）。 */
    public static final int LIMIT_MIN = 1;
    public static final int LIMIT_MAX = 100;
    public static final int LIMIT_DEFAULT = 20;

    /** 免责行（P3 页脚同文案的契约侧承载）。 */
    public static final String DISCLAIMER = "历史模拟回测，不构成投资建议";

    private final BacktestRunRepository store;
    private final BacktestJobRegistry registry;

    public BacktestRunsExe(BacktestRunRepository store, BacktestJobRegistry registry) {
        this.store = store;
        this.registry = registry;
    }

    /**
     * 本人 runs 倒序（{@code status} 可选过滤，SUCCEEDED/FAILED/CANCELLED 之外
     * 的值由调用方拒绝——本面 fail-closed 不静默吞）。
     */
    public List<Map<String, Object>> list(long userId, int limit, String status) {
        if (status != null && !Set.of("SUCCEEDED", "FAILED", "CANCELLED").contains(status)) {
            throw new IllegalArgumentException("status 必须是 SUCCEEDED|FAILED|CANCELLED: " + status);
        }
        int clamped = Math.min(LIMIT_MAX, Math.max(LIMIT_MIN, limit));
        return store.findRecentByUser(userId, clamped).stream()
                .filter(row -> status == null || status.equals(row.status()))
                .map(this::listRow)
                .toList();
    }

    /** 详情（run_key 定位取最新一条；跨用户/不存在 → null）。 */
    public Map<String, Object> detail(long userId, String runKey) {
        return store.findByUserAndKey(userId, runKey).map(this::detailRow).orElse(null);
    }

    // ── 投影 ─────────────────────────────────────────────────────────

    /** 列表行：摘要键 + 指标头三键（total_return/max_drawdown/sharpe，缺如实 null）。 */
    private Map<String, Object> listRow(BacktestRunRow row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("run_key", row.runKey());
        m.put("strategy_id", row.strategyId());
        m.put("status", row.status());
        m.put("start_date", row.startDate() == null ? null : row.startDate().toString());
        m.put("end_date", row.endDate() == null ? null : row.endDate().toString());
        m.put("duration_ms", row.durationMs());
        m.put("created_at", row.createdAt() == null ? null : row.createdAt().toEpochMilli());
        m.put("data_stale", dataStale(row.dataRevisionsJson()));
        Map<String, Object> metrics = parse(row.metricsJson());
        m.put("total_return", metrics.get("total_return"));
        m.put("max_drawdown", metrics.get("max_drawdown"));
        m.put("sharpe", metrics.get("sharpe"));
        m.put("n_trades", metrics.get("n_trades"));
        return m;
    }

    /** 详情行：完整 request/metrics + 世代对账 + 免责行。 */
    private Map<String, Object> detailRow(BacktestRunRow row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("run_key", row.runKey());
        m.put("strategy_id", row.strategyId());
        m.put("status", row.status());
        m.put("error_summary", row.errorSummary());
        m.put("start_date", row.startDate() == null ? null : row.startDate().toString());
        m.put("end_date", row.endDate() == null ? null : row.endDate().toString());
        m.put("duration_ms", row.durationMs());
        m.put("created_at", row.createdAt() == null ? null : row.createdAt().toEpochMilli());
        m.put("request", parse(row.requestJson()));
        m.put("metrics", parse(row.metricsJson()));
        m.put("data_revisions", parse(row.dataRevisionsJson()));
        m.put("data_stale", dataStale(row.dataRevisionsJson()));
        m.put("disclaimer", DISCLAIMER);
        return m;
    }

    /**
     * 世代对账：创建时戳 vs 当前 registry 世代，不一致 = stale（指标为当时口径）。
     * 任一侧缺失/损坏 → false（无法判定不硬造；与写侧「空表 = 未启用世代」同义）。
     */
    private boolean dataStale(String storedJson) {
        Map<String, String> current = registry.currentRevisions();
        if (current == null || current.isEmpty() || storedJson == null || storedJson.isBlank()) {
            return false;
        }
        try {
            Map<String, Object> stored = JSON.readValue(storedJson, MAP_TYPE);
            return !stored.equals(current);
        } catch (JacksonException e) {
            return false;
        }
    }

    /** jsonb 文本 → map（损坏/空 → 空 map 如实，不造「完整」假象）。 */
    private static Map<String, Object> parse(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JSON.readValue(json, MAP_TYPE);
        } catch (JacksonException e) {
            return Map.of();
        }
    }
}
