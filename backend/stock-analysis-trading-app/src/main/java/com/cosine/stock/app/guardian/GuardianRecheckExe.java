package com.cosine.stock.app.guardian;

import com.cosine.stock.app.backtest.BacktestJobExe;
import com.cosine.stock.app.backtest.BacktestRequests;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 守护复验编排执行体（票04；对偶上游 backtest/guardian_runtime.py
 * run_guardian_runtime :94-183 的 _check_one 流 :337-513）：
 *
 * <ol>
 *   <li>读全部档案 → strategy_ids 过滤 → retired 剔除（不自动回场，:135-137）；</li>
 *   <li>逐策略：新数据窗规划（不足 30 交易日 → skipped check）→ chooseK →
 *       等分窗口 → 每段 {@link BacktestJobExe#executeSync}（result_policy
 *       最小面：objective/n_trades/max_drawdown）→ robust_score → 三态门 →
 *       check 落档 + 状态转移；</li>
 *   <li>单策略失败隔离（error check，:689-699），不中断整体；</li>
 *   <li>trailing_reference 首跑一次性标定（最近 252 交易日整段回测回填，
 *       _calibrate_baseline :629-686）；</li>
 *   <li>每策略一条 progress 事件；run 汇总 {@code guardian-v1} 形状
 *       （:174-183）；全部终态由本类经 {@link GuardianRunRegistry#complete}
 *       落地（取消落 cancelled / 异常落 failed——submit 包装层只兜底）。</li>
 * </ol>
 *
 * <p>实现偏离登记（诚实面）：①上游段回测带用户参数 override
 * （_load_param_overrides :531），本仓策略参数覆盖存储面未建 → 段回测用策略
 * 默认参数；②上游 matrix_native 超集矩阵是 Python 引擎的等价性能优化，Java
 * 逐段 executeSync 直接回测（spec 关键决定 4）；③取消协作 = 策略边界检查
 * cancelRequested（无子进程信号文件）；④内部段回测不收回测配额闸（上游
 * 复验回测同样不计用户配额面）。
 */
@Component
public class GuardianRecheckExe implements GuardianRunExe.GuardianRunExecutor {

    private static final Logger log = LoggerFactory.getLogger(GuardianRecheckExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 标定窗口交易日数（上游 _CALIBRATE_TRADING_DAYS，guardian_runtime.py:47）。 */
    static final int CALIBRATE_TRADING_DAYS = 252;
    /** 汇总 results 截断（上游 :53）。 */
    private static final int MAX_RESULTS = 200;

    private final GuardianRunRegistry registry;
    private final GuardianProfileStore profiles;
    private final GuardianConfigExe config;
    private final BacktestJobExe backtest;
    private final com.cosine.stock.infrastructure.config.DataProperties dataProperties;

    public GuardianRecheckExe(GuardianRunRegistry registry, GuardianProfileStore profiles,
                              GuardianConfigExe config, BacktestJobExe backtest,
                              com.cosine.stock.infrastructure.config.DataProperties dataProperties) {
        this.registry = registry;
        this.profiles = profiles;
        this.config = config;
        this.backtest = backtest;
        this.dataProperties = dataProperties;
    }

    @Override
    public void execute(GuardianRunRegistry.GuardianRun run) {
        long started = System.currentTimeMillis();
        Map<String, Object> request = parseRequest(run.requestJson());
        String mode = String.valueOf(request.getOrDefault("mode", "recheck"));
        GuardianConfigRules.GuardianConfig cfg = config.load();
        GuardianCheckPolicy.Thresholds thresholds = thresholdsOf(request, cfg);

        List<Map<String, Object>> all = profiles.listProfiles();
        int[] skippedRetired = {0};
        List<Map<String, Object>> targets = new ArrayList<>(all.stream()
                .filter(p -> {
                    if (!"retired".equals(p.get("status"))) {
                        return true;
                    }
                    skippedRetired[0]++;
                    return false;
                })
                .toList());
        @SuppressWarnings("unchecked")
        List<String> strategyIds = (List<String>) request.get("strategy_ids");
        if (strategyIds != null) {
            targets.removeIf(p -> !strategyIds.contains(String.valueOf(p.get("strategy_id"))));
        }
        // combinations 模式：healthy 两两相关性扫描（票07，_run_combination_scan
        // :186-293）——单次整体执行，不走逐策略复验循环
        if ("combinations".equals(mode)) {
            completeCombinationScan(run, started, targets);
            return;
        }
        int total = targets.size();
        int done = 0;
        int checked = 0;
        int skipped = 0;
        int errors = 0;
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> profile : targets) {
            if (run.cancelRequested()) {
                completeCancelled(run, started, checked, skipped, errors,
                        skippedRetired[0], results);
                return;
            }
            String strategyId = String.valueOf(profile.get("strategy_id"));
            Map<String, Object> outcome;
            try {
                outcome = checkOne(run, profile, thresholds);
            } catch (Exception e) {
                log.warn("guardian check {} failed: {}", strategyId,
                        com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
                outcome = errorCheck(profiles, strategyId, run,
                        com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
                errors++;
            }
            String outcomeName = String.valueOf(outcome.get("outcome"));
            switch (outcomeName) {
                case "checked" -> checked++;
                case "skipped" -> skipped++;
                default -> errors++;
            }
            done++;
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("type", "guardian_progress");
            event.put("done", done);
            event.put("total", total);
            event.put("strategy_id", strategyId);
            event.put("outcome", outcomeName);
            event.put("verdict", outcome.get("verdict"));   // LinkedHashMap：verdict 可为 null
            registry.appendEvent(run, GuardianRunRegistry.GuardianRunEvents.PROGRESS, event);
            if (outcome.get("check") instanceof Map<?, ?> check) {
                @SuppressWarnings("unchecked")
                Map<String, Object> checkMap = (Map<String, Object>) check;
                if (!Boolean.TRUE.equals(checkMap.get("skipped"))
                        && checkMap.get("error") == null) {
                    results.add(checkMap);
                }
            }
        }
        Map<String, Object> summary = summary(started, "succeeded", checked, skipped,
                errors, skippedRetired[0], results);
        registry.complete(run,
                com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository.STATUS_SUCCEEDED,
                toJsonNode(summary), null);
    }

    // ── 单策略复验（_check_one :337-513）──

    @SuppressWarnings("unchecked")
    private Map<String, Object> checkOne(GuardianRunRegistry.GuardianRun run,
                                         Map<String, Object> profile,
                                         GuardianCheckPolicy.Thresholds thresholds) {
        String strategyId = String.valueOf(profile.get("strategy_id"));
        Map<String, Object> baseline = (Map<String, Object>) profile.get("baseline");
        if (baseline == null) {
            return errorCheck(profiles, strategyId, run, "档案缺基线（数据损坏）");
        }
        String objective = String.valueOf(baseline.get("objective"));
        if (!GuardianCheckPolicy.SUPPORTED_OBJECTIVES.contains(objective)) {
            return errorCheck(profiles, strategyId, run,
                    "objective 不在支持集合: " + objective);
        }
        Map<String, Object> metrics = (Map<String, Object>) baseline
                .getOrDefault("metrics", Map.of());
        LocalDate dataAsOf;
        try {
            dataAsOf = LocalDate.parse(String.valueOf(baseline.get("data_as_of")));
        } catch (DateTimeParseException | NullPointerException e) {
            return errorCheck(profiles, strategyId, run, "基线 data_as_of 缺失或非 ISO 日期");
        }

        // trailing_reference 首跑一次性标定（_calibrate_baseline :629-686）
        Double baselineScore = doubleOf(metrics.get("score"));
        if ("trailing_reference".equals(baseline.get("kind"))
                && (baselineScore == null || baselineScore.isNaN())) {
            Map<String, Object> calibration = calibrate(strategyId, objective);
            if (calibration == null) {
                return errorCheck(profiles, strategyId, run,
                        "基线标定回测失败（enriched 数据面缺失或回测异常）");
            }
            profiles.setBaselineMetrics(strategyId, calibration);
            baselineScore = (Double) calibration.get("score");
        }
        int baselineNTrades = doubleOf(metrics.getOrDefault("n_trades", 0)) == null
                ? 0 : (int) (double) doubleOf(metrics.getOrDefault("n_trades", 0));

        // 新数据窗规划（不足 30 交易日 → skipped，噪声窗口不做判定）
        List<LocalDate> partitions = enrichedPartitions();
        GuardianCheckPolicy.Window window = GuardianCheckPolicy.planNewDataWindow(
                partitions, dataAsOf, thresholds.minNewTradingDays());
        if (window == null) {
            Map<String, Object> check = baseCheck(run, objective);
            check.put("skipped", true);
            check.put("reason", "新交易日不足 " + thresholds.minNewTradingDays() + " 天，跳过本轮复验");
            profiles.appendCheck(strategyId, check);
            return Map.of("strategy_id", strategyId, "outcome", "skipped", "check", check);
        }

        // 切段回测
        int k = GuardianCheckPolicy.chooseK(window.start(), window.end(), thresholds.kMax());
        List<GuardianCheckPolicy.Window> segments = GuardianCheckPolicy.splitWindows(
                window.start(), window.end(), k);
        List<Double> scores = new ArrayList<>();
        List<Integer> trades = new ArrayList<>();
        int missingSegments = 0;
        Double worstDrawdown = null;
        for (GuardianCheckPolicy.Window segment : segments) {
            Map<String, Object> stats = segmentStats(strategyId, segment, objective);
            if (stats == null) {
                scores.add(null);
                trades.add(0);   // 段落失败的交易数按 0 计入（上游同语义）
                missingSegments++;
                continue;
            }
            scores.add((Double) stats.get("score"));
            trades.add((Integer) stats.get("n_trades"));
            Double dd = (Double) stats.get("max_drawdown");
            if (dd != null && (worstDrawdown == null || dd < worstDrawdown)) {
                worstDrawdown = dd;
            }
        }
        GuardianCheckPolicy.Robust robust = GuardianCheckPolicy.robustScore(scores);
        boolean incompleteData = missingSegments > 0;
        Double currentScore = Double.isFinite(robust.score()) ? robust.score() : null;
        int nTradesTotal = trades.stream().mapToInt(Integer::intValue).sum();
        double baselineScorePrim = baselineScore == null ? 0.0 : baselineScore;

        GuardianCheckPolicy.Verdict verdict = GuardianCheckPolicy.evaluateCheck(
                objective, baselineScorePrim, baselineNTrades,
                currentScore, nTradesTotal, worstDrawdown, thresholds,
                incompleteData, missingSegments);

        // check 落档（上游 runtime:481-502 形状；robust 有限值或 null）
        Map<String, Object> check = baseCheck(run, objective);
        check.put("skipped", false);
        check.put("window_start", window.start().toString());
        check.put("window_end", window.end().toString());
        check.put("k", k);
        check.put("segment_scores", scores);
        check.put("segment_trades", trades);
        Map<String, Object> robustClean = new LinkedHashMap<>();
        robustClean.put("median", robust.median());
        robustClean.put("worst", robust.worst());
        robustClean.put("spread", robust.spread());
        robustClean.put("score", Double.isFinite(robust.score()) ? robust.score() : null);
        check.put("robust", robustClean);
        check.put("n_trades_total", nTradesTotal);
        check.put("worst_drawdown", worstDrawdown);
        check.put("degradation_pct", verdict.degradationPct());
        check.put("verdict", verdict.status());
        check.put("reasons", verdict.reasons());
        check.put("incomplete", incompleteData);
        profiles.appendCheck(strategyId, check);
        // 状态转移：healthy/watch/retired 直映射（store 内 status_since 仅变化刷）
        profiles.setStatus(strategyId, verdict.status(),
                verdict.reasons().isEmpty() ? null : String.join("; ", verdict.reasons()));
        return Map.of("strategy_id", strategyId, "outcome", "checked",
                "verdict", verdict.status(), "check", check);
    }

    // ── 标定（_calibrate_baseline :629-686）──

    /** 最近 252 个交易日整段单次回测回填基线 metrics；数据面不足/失败 → null。 */
    private Map<String, Object> calibrate(String strategyId, String objective) {
        List<LocalDate> partitions = enrichedPartitions();
        if (partitions.size() < CALIBRATE_TRADING_DAYS) {
            return null;
        }
        List<LocalDate> window = partitions.subList(partitions.size() - CALIBRATE_TRADING_DAYS,
                partitions.size());
        Map<String, Object> stats = segmentStats(strategyId,
                new GuardianCheckPolicy.Window(window.getFirst(), window.getLast()), objective);
        if (stats == null || !(stats.get("score") instanceof Double score)) {
            return null;
        }
        Map<String, Object> calibration = new LinkedHashMap<>();
        calibration.put("score", score);
        calibration.put("n_trades", stats.getOrDefault("n_trades", 0));
        calibration.put("max_drawdown", stats.get("max_drawdown"));
        calibration.put("window_start", window.getFirst().toString());
        calibration.put("window_end", window.getLast().toString());
        return calibration;
    }

    // ── 段回测（result_policy 最小面）──

    /**
     * 单段回测 → {score, n_trades, max_drawdown}；失败 → null（missing 段）。
     * executeSync 不走配额闸（内部循环面——上游复验回测同样不计用户配额）。
     */
    private Map<String, Object> segmentStats(String strategyId,
                                             GuardianCheckPolicy.Window segment,
                                             String objective) {
        try {
            // 参数面：策略默认参数（paramsJson=null，偏离①）+ TSP 缺省口径
            // （runBasic 同款：close_t 匹配、费率 0.02%/滑点 5bp、满仓等权）
            BacktestRequests.StrategyParams params = new BacktestRequests.StrategyParams(
                    strategyId, List.of(), segment.start(), segment.end(),
                    null, null, "close_t", null, null,
                    0.0002, null, null, 5.0,
                    10, 1.0, 1_000_000.0, "equal", "position", 5, "stock",
                    false, null, null, null, false);
            Map<String, Object> payload = backtest.executeSync(params);
            if (payload.get("error") != null) {
                return null;
            }
            Map<String, Object> stats = castMap(payload.get("stats"));
            if (stats == null) {
                return null;
            }
            Object scoreValue = stats.get(objective);
            Double score = scoreValue instanceof Number n ? n.doubleValue() : null;
            if (score == null) {
                return null;   // stats 缺该指标键 → 段按失败计（诚实降级）
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("score", score);
            out.put("n_trades", stats.get("n_trades") instanceof Number n ? n.intValue() : 0);
            out.put("max_drawdown", stats.get("max_drawdown") instanceof Number n
                    ? n.doubleValue() : null);
            return out;
        } catch (Exception e) {
            log.info("guardian segment backtest failed {} {}: {}", strategyId, segment,
                    com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
            return null;
        }
    }

    // ── combinations 模式（票07；_run_combination_scan :186-293 逐段对偶）──

    /** 窗口交易日数（上游 _COMBINATION_WINDOW_TRADING_DAYS :50）。 */
    static final int COMBINATION_WINDOW_TRADING_DAYS = 126;
    /** 共同日下限（上游 _COMBINATION_MIN_COMMON_DAYS :51）。 */
    static final int COMBINATION_MIN_COMMON_DAYS = 30;
    /** 相关上限（上游 _COMBINATION_MAX_CORR :52；≤ 才入建议）。 */
    static final double COMBINATION_MAX_CORR = 0.70;
    /** 每策略 equity 点数下限（上游 :296-312 点数须 ≥31）。 */
    private static final int COMBINATION_MIN_EQUITY_POINTS = 31;

    /**
     * healthy 档案两两相关性扫描：最近 126 交易日整窗单次回测取 equity 日收益，
     * Pearson 只算共同日期；corr ≤ 0.70 产出建议（corr 升序截 10）落
     * combinations.json。<b>只产建议，不自动建组合</b>（:196-199）。
     */
    private void completeCombinationScan(GuardianRunRegistry.GuardianRun run, long started,
                                         List<Map<String, Object>> targets) {
        List<Map<String, Object>> healthy = targets.stream()
                .filter(p -> "healthy".equals(p.get("status"))).toList();
        int healthyCount = healthy.size();
        int pairsEvaluated = 0;
        int errors = 0;
        List<Map<String, Object>> suggestions = new ArrayList<>();
        List<Map<String, Object>> resultDetails = new ArrayList<>();

        if (healthyCount >= 2) {
            List<LocalDate> partitions = enrichedPartitions();
            if (partitions.size() < GuardianCheckPolicy.MIN_NEW_TRADING_DAYS) {
                // 数据窗不足 30 日 → error（run failed，:219-226）
                registry.complete(run,
                        com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository.STATUS_FAILED,
                        null, "组合扫描数据窗不足：enriched 分区 "
                                + partitions.size() + " 个交易日 < 30");
                return;
            }
            List<LocalDate> window = partitions.subList(
                    Math.max(0, partitions.size() - COMBINATION_WINDOW_TRADING_DAYS),
                    partitions.size());
            GuardianCheckPolicy.Window span = new GuardianCheckPolicy.Window(
                    window.getFirst(), window.getLast());

            // 每策略整窗单次回测 → 日收益序列（date → return）
            Map<String, Map<LocalDate, Double>> returns = new LinkedHashMap<>();
            for (Map<String, Object> profile : healthy) {
                if (run.cancelRequested()) {
                    completeCancelled(run, started, 0, 0, errors, 0, List.of());
                    return;
                }
                String strategyId = String.valueOf(profile.get("strategy_id"));
                Map<LocalDate, Double> daily = dailyReturns(strategyId, span);
                if (daily == null) {
                    errors++;
                    resultDetails.add(Map.of("strategy_id", strategyId,
                            "error", "整窗回测失败或点数不足"));
                    continue;
                }
                returns.put(strategyId, daily);
            }
            // 两两 Pearson（共同日期）
            List<String> ids = new ArrayList<>(returns.keySet());
            for (int i = 0; i < ids.size(); i++) {
                for (int j = i + 1; j < ids.size(); j++) {
                    pairsEvaluated++;
                    Double corr = pearson(returns.get(ids.get(i)), returns.get(ids.get(j)));
                    int commonDays = corr == null ? 0
                            : commonDays(returns.get(ids.get(i)), returns.get(ids.get(j)));
                    if (corr == null || commonDays < COMBINATION_MIN_COMMON_DAYS) {
                        resultDetails.add(Map.of("a", ids.get(i), "b", ids.get(j),
                                "error", "共同交易日不足 " + COMBINATION_MIN_COMMON_DAYS));
                        continue;
                    }
                    if (corr <= COMBINATION_MAX_CORR) {
                        Map<String, Object> suggestion = new LinkedHashMap<>();
                        suggestion.put("a", ids.get(i));
                        suggestion.put("b", ids.get(j));
                        suggestion.put("corr", Math.round(corr * 10000.0) / 10000.0);
                        suggestion.put("common_days", commonDays);
                        suggestions.add(suggestion);
                    }
                }
            }
            suggestions.sort(Comparator.comparingDouble(s ->
                    ((Number) s.get("corr")).doubleValue()));
        }

        Map<String, Object> combinations = new LinkedHashMap<>();
        combinations.put("schema_version", 1);
        combinations.put("generated_at", java.time.Instant.now().toString());
        combinations.put("window_start", healthyCount >= 2
                ? enrichedPartitions().stream().skip(Math.max(0,
                        enrichedPartitions().size() - COMBINATION_WINDOW_TRADING_DAYS))
                        .findFirst().map(LocalDate::toString).orElse(null)
                : null);
        combinations.put("window_end", healthyCount >= 2
                ? enrichedPartitions().stream().reduce((a, b) -> b)
                        .map(LocalDate::toString).orElse(null)
                : null);
        combinations.put("pairs_evaluated", pairsEvaluated);
        combinations.put("suggestions", suggestions);
        // 无条件写（空建议也覆盖旧文件——上游 :280-286 同语义，防陈旧建议残留）
        profiles.writeCombinations(combinations);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("status", "succeeded");
        summary.put("mode", "combinations");
        summary.put("healthy_count", healthyCount);
        summary.put("pairs_evaluated", pairsEvaluated);
        summary.put("suggestions", suggestions.size());
        summary.put("results", resultDetails.size() > 20
                ? resultDetails.subList(0, 20) : resultDetails);
        summary.put("elapsed_ms", System.currentTimeMillis() - started);
        registry.complete(run,
                com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository.STATUS_SUCCEEDED,
                toJsonNode(summary), null);
    }

    /** 整窗单次回测 → {date → 日收益率}；点数不足/失败 → null（:296-312 同门槛）。 */
    private Map<LocalDate, Double> dailyReturns(String strategyId,
                                                GuardianCheckPolicy.Window span) {
        try {
            BacktestRequests.StrategyParams params = new BacktestRequests.StrategyParams(
                    strategyId, List.of(), span.start(), span.end(),
                    null, null, "close_t", null, null,
                    0.0002, null, null, 5.0,
                    10, 1.0, 1_000_000.0, "equal", "position", 5, "stock",
                    false, null, null, null, false);
            Map<String, Object> payload = backtest.executeSync(params);
            if (payload.get("error") != null) {
                return null;
            }
            if (!(payload.get("equity_curve") instanceof List<?> curve)
                    || curve.size() < COMBINATION_MIN_EQUITY_POINTS) {
                return null;
            }
            Map<LocalDate, Double> out = new LinkedHashMap<>();
            Double previous = null;
            for (Object item : curve) {
                if (!(item instanceof Map<?, ?> point)) {
                    continue;
                }
                Object dateValue = point.get("date");
                Object valueValue = point.get("value");
                if (dateValue == null || !(valueValue instanceof Number n)) {
                    continue;
                }
                LocalDate date;
                try {
                    date = LocalDate.parse(String.valueOf(dateValue));
                } catch (DateTimeParseException e) {
                    continue;
                }
                double value = n.doubleValue();
                if (previous != null && previous != 0.0) {
                    out.put(date, value / previous - 1);
                }
                previous = value;
            }
            return out.size() >= COMBINATION_MIN_EQUITY_POINTS - 1 ? out : null;
        } catch (Exception e) {
            log.info("guardian combination backtest failed {}: {}",
                    strategyId, com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
            return null;
        }
    }

    /** 共同日期上的 Pearson 相关系数；共同日 <30 → null（:315-330）。 */
    private static Double pearson(Map<LocalDate, Double> a, Map<LocalDate, Double> b) {
        List<LocalDate> common = new ArrayList<>(a.keySet());
        common.retainAll(b.keySet());
        if (common.size() < COMBINATION_MIN_COMMON_DAYS) {
            return null;
        }
        int n = common.size();
        double sumA = 0, sumB = 0;
        for (LocalDate d : common) {
            sumA += a.get(d);
            sumB += b.get(d);
        }
        double meanA = sumA / n, meanB = sumB / n;
        double cov = 0, varA = 0, varB = 0;
        for (LocalDate d : common) {
            double da = a.get(d) - meanA;
            double db = b.get(d) - meanB;
            cov += da * db;
            varA += da * da;
            varB += db * db;
        }
        if (varA == 0 || varB == 0) {
            return null;   // 零方差（如全程无持仓）不可判
        }
        return cov / Math.sqrt(varA * varB);
    }

    private static int commonDays(Map<LocalDate, Double> a, Map<LocalDate, Double> b) {
        List<LocalDate> common = new ArrayList<>(a.keySet());
        common.retainAll(b.keySet());
        return common.size();
    }

    // ── 辅助 ──

    private List<LocalDate> enrichedPartitions() {
        Path enriched = Path.of(dataProperties.getDir(), "kline_daily_enriched");
        List<LocalDate> dates = new ArrayList<>();
        if (Files.isDirectory(enriched)) {
            try (var stream = Files.list(enriched)) {
                for (String name : stream.map(p -> p.getFileName().toString()).toList()) {
                    if (name.startsWith("date=")) {
                        try {
                            dates.add(LocalDate.parse(name.substring("date=".length())));
                        } catch (DateTimeParseException ignored) {
                            // 非分区目录跳过
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("guardian enriched calendar scan failed: {}",
                        com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
            }
        }
        dates.sort(Comparator.naturalOrder());
        return dates;
    }

    private GuardianCheckPolicy.Thresholds thresholdsOf(Map<String, Object> request,
                                                        GuardianConfigRules.GuardianConfig cfg) {
        double watch = cfg.watchPct();
        double retire = cfg.retirePct();
        int kMax = cfg.kMax();
        if (request.get("thresholds") instanceof Map<?, ?> t) {
            if (t.get("watch_pct") instanceof Number n) {
                watch = n.doubleValue();
            }
            if (t.get("retire_pct") instanceof Number n) {
                retire = n.doubleValue();
            }
            if (t.get("k_max") instanceof Number n) {
                kMax = n.intValue();
            }
        }
        return new GuardianCheckPolicy.Thresholds(watch, retire, -0.30, kMax,
                GuardianCheckPolicy.MIN_NEW_TRADING_DAYS);
    }

    private Map<String, Object> parseRequest(String requestJson) {
        try {
            return JSON.readValue(requestJson,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, Object> baseCheck(GuardianRunRegistry.GuardianRun run,
                                                 String objective) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("checked_at", java.time.Instant.now().toString());
        check.put("run_id", run.runId());
        check.put("objective", objective);
        return check;
    }

    /** error check（_record_simple_check :689-699）：只记 checked_at/run_id/error[:500]。 */
    private static Map<String, Object> errorCheck(GuardianProfileStore profiles,
                                                  String strategyId,
                                                  GuardianRunRegistry.GuardianRun run,
                                                  String error) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("checked_at", java.time.Instant.now().toString());
        check.put("run_id", run.runId());
        check.put("error", error.length() > 500 ? error.substring(0, 500) : error);
        profiles.appendCheck(strategyId, check);
        return Map.of("strategy_id", strategyId, "outcome", "error", "check", check);
    }

    private static Map<String, Object> summary(long started, String status, int checked,
                                               int skipped, int errors, int skippedRetired,
                                               List<Map<String, Object>> results) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("status", status);
        summary.put("algorithm_version", GuardianCheckPolicy.ALGORITHM_VERSION);
        summary.put("checked", checked);
        summary.put("skipped", skipped);
        summary.put("errors", errors);
        summary.put("skipped_retired", skippedRetired);
        summary.put("results", results.size() > MAX_RESULTS ? results.subList(0, MAX_RESULTS)
                : results);
        summary.put("elapsed_ms", System.currentTimeMillis() - started);
        return summary;
    }

    private void completeCancelled(GuardianRunRegistry.GuardianRun run, long started,
                                   int checked, int skipped, int errors, int skippedRetired,
                                   List<Map<String, Object>> results) {
        Map<String, Object> partial = summary(started, "cancelled", checked, skipped,
                errors, skippedRetired, results);
        registry.complete(run,
                com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository.STATUS_CANCELLED,
                toJsonNode(partial), null);
    }

    private static Double doubleOf(Object value) {
        return value instanceof Number n ? n.doubleValue() : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private static JsonNode toJsonNode(Object value) {
        return JSON.valueToTree(value);
    }
}
