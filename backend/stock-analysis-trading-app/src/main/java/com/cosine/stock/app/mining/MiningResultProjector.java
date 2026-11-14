package com.cosine.stock.app.mining;

import com.cosine.stock.app.mining.MiningRunRegistry.MiningRun;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 挖掘 run 结果投影（票 M4.5-04；TSP api/mining.py {@code _project_result} 镜像）。
 * result 端点从 worker 产物 parquet（candidates/correlation/factors/folds）读回并
 * 投影为 JSON——Java 真实消费上游产物（M4 对拍精神），输出形状逐键对齐 TSP，
 * 前端零改动。
 *
 * <ul>
 *   <li><b>读取</b>：duckdb_jdbc {@code read_parquet}（polars 产物无 avro schema——
 *       parquet-avro 只覆盖本仓自产面；Python 侧同生态）；</li>
 *   <li><b>候选达标门</b>：镜像 TSP {@code evaluate_candidate_gate}（≥2 有效折 /
 *       正折占比 ≥ 2/3 / OOS sharpe ≥ 0.5 / 回撤 ≥ -25% / OOS 笔数 ≥ 60；
 *       confidence=low 天然不达标——exploratory 只能 pending）；</li>
 *   <li><b>数值语义</b>：非有限浮点（NaN/Inf）一律 null（TSP {@code _finite}
 *       镜像——JSON 序列化不允许 non-numeric，且 null 保留不补零）；</li>
 *   <li><b>隔离</b>：调用方（控制器）按 user 谓词先行定位 run，本类不重做授权。</li>
 * </ul>
 */
@Component
public class MiningResultProjector {

    private static final Logger log = LoggerFactory.getLogger(MiningResultProjector.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    /** TSP GATE_* 常量（backend/app/backtest/mining.py:27-31 镜像）。 */
    static final int GATE_MIN_VALID_FOLDS = 2;
    static final double GATE_MIN_POSITIVE_FOLD_RATIO = 2.0 / 3.0;
    static final double GATE_MIN_OOS_SHARPE = 0.5;
    static final double GATE_MAX_DRAWDOWN = -0.25;
    static final int GATE_MIN_TRADES = 60;

    /** 产物 64MB 读取上限（TSP _MAX_ARTIFACT_BYTES 镜像）。 */
    static final long MAX_ARTIFACT_BYTES = 64L * 1024 * 1024;

    private final MiningDataPlane dataPlane;

    public MiningResultProjector(MiningDataPlane dataPlane) {
        this.dataPlane = dataPlane;
    }

    /**
     * @param run 已终态成功族 run（result 端点调用方先行门槛校验——非终态 409/
     *            失败终态 422 不在本类）
     * @return TSP {@code _project_result} 形状 Map
     */
    public Map<String, Object> project(MiningRun run) {
        JsonNode summary = run.summary();
        String runId = run.runId();
        Path runDir = dataPlane.dataDir().resolve("research").resolve("mining")
                .resolve("runs").resolve(runId);
        List<Map<String, Object>> factors = readArtifact(runDir, "factors");
        Double corrThreshold = finite(parse(run.requestJson()).path("correlation_threshold").asDouble(0.75));
        Map<String, Object> correlation = projectCorrelation(readArtifact(runDir, "correlation"),
                corrThreshold == null ? 0.75 : corrThreshold);
        List<Map<String, Object>> foldRecords = readArtifact(runDir, "folds");
        List<Map<String, Object>> candidates = projectCandidates(
                readArtifact(runDir, "candidates"), foldRecords);
        String selectedSignature = candidates.isEmpty() ? null
                : String.valueOf(candidates.getFirst().get("signature"));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("run_id", runId);
        result.put("methodology_version", text(summary, "methodology_version", "factor_v2"));
        result.put("algorithm_version", text(summary, "algorithm_version", "mining_v2"));
        result.put("data_as_of", nullableText(summary, "data_as_of"));
        result.put("request_summary", requestSummary(run));
        result.put("summary", summaryProjection(summary));
        result.put("factors", factors);
        result.put("correlation", correlation);
        result.put("regimes", projectRegimes(foldRecords, selectedSignature));
        result.put("candidates", candidates);
        result.put("folds", publicFolds(foldRecords, selectedSignature));
        result.put("telemetry", telemetry(summary));
        return result;
    }

    // ─────────────────────────────────────────────── TSP 投影镜像

    /** TSP _request_summary（manifest.request 面）。 */
    private Map<String, Object> requestSummary(MiningRun run) {
        JsonNode request = parse(run.requestJson());
        List<String> factorNames = stringList(request, "factor_names");
        List<String> strategyIds = stringList(request, "strategy_ids");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asset_type", text(request, "asset_type", "stock"));
        out.put("budget_profile", text(request, "budget_profile", "balanced"));
        out.put("start", nullableText(request, "start"));
        out.put("end", nullableText(request, "end"));
        out.put("factor_count", factorNames.size());
        out.put("strategy_count", strategyIds.size());
        out.put("commission_pct", finite(request, "commission_pct"));
        out.put("stamp_tax_pct", finite(request, "stamp_tax_pct"));
        out.put("slippage_bps", finite(request, "slippage_bps"));
        out.put("correlation_threshold", finite(request, "correlation_threshold"));
        return out;
    }

    /** 紧凑 summary（TSP _summary_projection 镜像；_project_run.summary 面）。 */
    public Map<String, Object> summaryCompact(JsonNode summary) {
        if (summary == null || !summary.isObject()) {
            return null;
        }
        return summaryProjection(summary);
    }

    /** TSP _summary_projection。 */
    private Map<String, Object> summaryProjection(JsonNode summary) {
        JsonNode worker = worker(summary);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("factor_count", intOf(summary, "factor_count"));
        out.put("selected_factor_count", intOf(summary, "selected_factor_count"));
        out.put("candidate_count", intOf(summary, "candidate_count"));
        out.put("valid_fold_count", intOf(summary, "valid_fold_count"));
        out.put("skipped_fold_count", intOf(summary, "skipped_fold_count"));
        out.put("confidence", text(summary, "confidence", "low"));
        out.put("budget_exhausted", boolOf(summary, "budget_exhausted"));
        out.put("elapsed_ms", finite(summary, "elapsed_ms"));
        out.put("peak_rss_bytes", optionalInt(worker, "peak_rss_bytes"));
        return out;
    }

    /** TSP _project_result.telemetry。 */
    private Map<String, Object> telemetry(JsonNode summary) {
        JsonNode worker = worker(summary);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("elapsed_ms", finite(summary, "elapsed_ms"));
        out.put("peak_rss_bytes", optionalInt(worker, "peak_rss_bytes"));
        out.put("panel_scans", optionalInt(summary, "panel_scans"));
        out.put("matrix_bytes", optionalInt(summary, "matrix_bytes"));
        out.put("serialized_result_bytes", optionalInt(worker, "serialized_result_bytes"));
        out.put("phase_ms", finiteMapping(summary, "phase_ms"));
        return out;
    }

    /** TSP _project_correlation（labels/matrix/pair_counts/threshold——threshold 由
     *  调用方从 request 回填，缺省 0.75；vendored 前端阈值渲染依赖此键）。 */
    Map<String, Object> projectCorrelation(List<Map<String, Object>> rows, Double threshold) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> labels = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            addLabel(labels, row.get("factor_x"));
            addLabel(labels, row.get("factor_y"));
        }
        Collections.sort(labels);
        Map<String, Integer> positions = new LinkedHashMap<>();
        for (int i = 0; i < labels.size(); i++) {
            positions.put(labels.get(i), i);
        }
        List<List<Object>> matrix = new ArrayList<>();
        List<List<Object>> counts = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            matrix.add(newRow(labels.size()));
            counts.add(newRow(labels.size()));
        }
        for (Map<String, Object> row : rows) {
            Integer left = positions.get(str(row.get("factor_x")));
            Integer right = positions.get(str(row.get("factor_y")));
            if (left == null || right == null) {
                continue;
            }
            matrix.get(left).set(right, finite(row.get("rho")));
            counts.get(left).set(right, optionalInt(row.get("pair_count")));
        }
        out.put("labels", labels);
        out.put("matrix", matrix);
        out.put("pair_counts", counts);
        out.put("threshold", threshold != null ? threshold : 0.75);
        return out;
    }

    /** TSP _project_candidates（gate + folds 装配 + oos_sharpe 降序）。 */
    List<Map<String, Object>> projectCandidates(List<Map<String, Object>> rows,
                                                List<Map<String, Object>> foldRecords) {
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> candidate = clean(row);
            candidate.remove("definition_json");
            candidate.remove("factor_names_json");
            candidate.put("factor_names", jsonStringList(row.get("factor_names_json")));
            String signature = str(row.get("signature"));
            candidate.put("folds", publicFoldsForSignature(foldRecords, signature));
            candidate.put("gate", gate(
                    str(row.get("confidence")),
                    optionalInt(row.get("valid_folds")),
                    finite(row.get("oos_positive_fold_ratio")),
                    finite(row.get("oos_sharpe")),
                    finite(row.get("oos_max_drawdown")),
                    optionalInt(row.get("oos_n_trades"))));
            candidates.add(candidate);
        }
        candidates.sort((a, b) -> {
            double sa = finiteOrNegInf(a.get("oos_sharpe"));
            double sb = finiteOrNegInf(b.get("oos_sharpe"));
            int bySharpe = Double.compare(sb, sa);
            if (bySharpe != 0) {
                return bySharpe;
            }
            return String.valueOf(a.get("signature")).compareTo(String.valueOf(b.get("signature")));
        });
        return candidates;
    }

    /** TSP _public_fold 子集（overall 面 + 选中候选）。 */
    private List<Map<String, Object>> publicFolds(List<Map<String, Object>> foldRecords,
                                                  String signature) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : foldRecords) {
            if (!"overall".equals(str(row.get("regime_state")))) {
                continue;
            }
            if (signature != null && !signature.equals(str(row.get("candidate_signature")))) {
                continue;
            }
            out.add(publicFold(row));
        }
        return out;
    }

    private List<Map<String, Object>> publicFoldsForSignature(List<Map<String, Object>> foldRecords,
                                                              String signature) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : foldRecords) {
            if (!"overall".equals(str(row.get("regime_state")))) {
                continue;
            }
            if (!signature.equals(str(row.get("candidate_signature")))) {
                continue;
            }
            out.add(publicFold(row));
        }
        return out;
    }

    /** TSP _public_fold 键子集。 */
    private static Map<String, Object> publicFold(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("fold", "label", "train_start", "train_end",
                "test_start", "test_end", "selected_factors", "total_return",
                "sharpe", "max_drawdown", "n_trades", "skipped", "reason",
                "evaluation_kind")) {
            out.put(key, row.get(key));
        }
        return out;
    }

    /** TSP _project_regimes（overall/strong/range/weak 聚合）。 */
    private List<Map<String, Object>> projectRegimes(List<Map<String, Object>> foldRecords,
                                                     String signature) {
        Map<String, String> labels = Map.of(
                "overall", "整体", "strong", "强势", "range", "震荡", "weak", "弱势");
        List<Map<String, Object>> out = new ArrayList<>();
        for (String state : List.of("overall", "strong", "range", "weak")) {
            List<Map<String, Object>> rows = foldRecords.stream()
                    .filter(row -> state.equals(str(row.get("regime_state"))))
                    .filter(row -> signature == null
                            || signature.equals(str(row.get("candidate_signature"))))
                    .filter(row -> row.get("skipped") == null
                            || !Boolean.TRUE.equals(row.get("skipped")))
                    .toList();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("state", state);
            entry.put("label", labels.get(state));
            entry.put("n_dates", rows.stream().mapToInt(row -> intOrZero(row.get("n_dates"))).sum());
            entry.put("total_return", meanOf(rows, "total_return"));
            entry.put("sharpe", meanOf(rows, "sharpe"));
            entry.put("max_drawdown", minimumOf(rows, "max_drawdown"));
            out.add(entry);
        }
        return out;
    }

    // ─────────────────────────────────────────────── 达标门（TSP 镜像）

    static Map<String, Object> gate(String confidence, Integer validFolds, Double positiveRatio,
                                    Double sharpe, Double maxDrawdown, Integer nTrades) {
        List<String> reasons = new ArrayList<>();
        if ("low".equals(confidence)) {
            reasons.add("exploratory results can only be saved as pending candidates");
        }
        if (validFolds == null || validFolds < GATE_MIN_VALID_FOLDS) {
            reasons.add("requires at least " + GATE_MIN_VALID_FOLDS
                    + " valid outer folds (got " + (validFolds == null ? "none" : validFolds) + ")");
        }
        if (positiveRatio == null || positiveRatio < GATE_MIN_POSITIVE_FOLD_RATIO) {
            reasons.add("requires a positive-return fold ratio of at least "
                    + String.format("%.2f", GATE_MIN_POSITIVE_FOLD_RATIO));
        }
        if (sharpe == null || sharpe < GATE_MIN_OOS_SHARPE) {
            reasons.add("requires an OOS Sharpe of at least " + GATE_MIN_OOS_SHARPE);
        }
        if (maxDrawdown == null || maxDrawdown < GATE_MAX_DRAWDOWN) {
            reasons.add("requires a max drawdown no worse than "
                    + Math.abs(GATE_MAX_DRAWDOWN) * 100 + "%");
        }
        if (nTrades == null || nTrades < GATE_MIN_TRADES) {
            reasons.add("requires at least " + GATE_MIN_TRADES + " OOS trades");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("qualified", reasons.isEmpty());
        out.put("reasons", reasons);
        return out;
    }

    // ─────────────────────────────────────────────── duckdb 读取

    /** read_parquet → 行列表（clean record；NaN/Inf → null）。 */
    List<Map<String, Object>> readArtifact(Path runDir, String name) {
        Path file = runDir.resolve(name + ".parquet");
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("mining artifact is unavailable: " + file);
        }
        try {
            if (Files.size(file) > MAX_ARTIFACT_BYTES) {
                throw new IllegalStateException("mining artifact exceeds size limit: " + name);
            }
        } catch (IOException e) {
            throw new IllegalStateException("mining artifact stat failed: " + file, e);
        }
        String path = file.toAbsolutePath().normalize().toString().replace('\\', '/');
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = conn.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT * FROM read_parquet('" + path.replace("'", "''") + "')")) {
            ResultSetMetaData meta = rs.getMetaData();
            int columns = meta.getColumnCount();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= columns; i++) {
                    row.put(meta.getColumnLabel(i), finiteValue(rs.getObject(i)));
                }
                rows.add(row);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("mining artifact read failed via duckdb: " + file, e);
        }
        return rows;
    }

    /** NaN/Inf 浮点 → null（TSP _finite 镜像；JSON 序列化不允 non-numeric）。 */
    private static Object finiteValue(Object value) {
        if (!(value instanceof Number number)) {
            return value;
        }
        if (value instanceof Double d) {
            return Double.isFinite(d) ? d : null;
        }
        if (value instanceof Float f) {
            return Float.isFinite(f) ? Double.valueOf(f.doubleValue()) : null;
        }
        return number;
    }

    // ─────────────────────────────────────────────── 小工具

    private static JsonNode parse(String json) {
        try {
            return json == null || json.isBlank() ? JSON.createObjectNode() : JSON.readTree(json);
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    private static JsonNode worker(JsonNode summary) {
        return summary != null && summary.isObject() && summary.get("worker") != null
                && summary.get("worker").isObject() ? summary.get("worker") : JSON.createObjectNode();
    }

    private static String text(JsonNode node, String key, String fallback) {
        JsonNode value = node == null ? null : node.get(key);
        if (value != null && !value.isNull() && value.isTextual() && !value.asText().isEmpty()) {
            return value.asText();
        }
        return fallback;
    }

    private static String nullableText(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        if (value == null || value.isNull() || value.asText().isEmpty()) {
            return null;
        }
        return value.asText();
    }

    private static List<String> stringList(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        List<String> out = new ArrayList<>();
        if (value != null && value.isArray()) {
            value.forEach(item -> out.add(item.asText()));
        }
        return out;
    }

    private static int intOf(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        return value == null || value.isNull() || value.isMissingNode() ? 0 : value.asInt();
    }

    private static boolean boolOf(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        return value != null && value.asBoolean(false);
    }

    private static Double finite(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        return finite(value.asDouble());
    }

    private static Double finite(Object value) {
        if (value == null) {
            return null;
        }
        double number;
        try {
            number = Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
        return Double.isFinite(number) ? number : null;
    }

    private static double finiteOrNegInf(Object value) {
        Double number = finite(value);
        return number == null ? Double.NEGATIVE_INFINITY : number;
    }

    private static Integer optionalInt(Object value) {
        Double number = finite(value);
        return number == null ? null : Integer.valueOf((int) Math.round(number));
    }

    private static Integer optionalInt(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        return optionalInt(value.asDouble());
    }

    private static Map<String, Object> finiteMapping(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        if (value == null || !value.isObject()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        value.fields().forEachRemaining(entry -> {
            Double number = finite(entry.getValue().asDouble());
            if (number != null) {
                out.put(entry.getKey(), number);
            }
        });
        return out;
    }

    private static List<String> jsonStringList(Object value) {
        if (!(value instanceof String raw)) {
            return List.of();
        }
        try {
            JsonNode parsed = JSON.readTree(raw);
            if (parsed != null && parsed.isArray()) {
                List<String> out = new ArrayList<>();
                parsed.forEach(item -> out.add(item.asText()));
                return out;
            }
        } catch (IOException ignored) {
            // 非法 JSON：空列表（TSP _json_string_list 失败同样降级）
        }
        return List.of();
    }

    private static Map<String, Object> clean(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((key, value) -> out.put(key, value instanceof Double d && !Double.isFinite(d)
                ? null : value));
        return out;
    }

    private static void addLabel(List<String> labels, Object value) {
        String label = str(value);
        if (!labels.contains(label)) {
            labels.add(label);
        }
    }

    private static List<Object> newRow(int size) {
        List<Object> row = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            row.add(null);
        }
        return row;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int intOrZero(Object value) {
        Double number = finite(value);
        return number == null ? 0 : (int) Math.round(number);
    }

    private static Double meanOf(List<Map<String, Object>> rows, String key) {
        double sum = 0;
        int count = 0;
        for (Map<String, Object> row : rows) {
            Double number = finite(row.get(key));
            if (number != null) {
                sum += number;
                count++;
            }
        }
        return count == 0 ? null : sum / count;
    }

    private static Double minimumOf(List<Map<String, Object>> rows, String key) {
        Double min = null;
        for (Map<String, Object> row : rows) {
            Double number = finite(row.get(key));
            if (number != null && (min == null || number < min)) {
                min = number;
            }
        }
        return min;
    }
}
