package com.cosine.stock.app.backtest;

import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.client.exception.BacktestErrors;
import com.cosine.stock.domain.backtest.MatcherConfig;
import com.cosine.stock.domain.backtest.SimResult;
import com.cosine.stock.domain.backtest.SimStats;
import com.cosine.stock.domain.backtest.StrategyBacktestService;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyParam;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.optimize.OptimizerGuards;
import com.cosine.stock.domain.strategy.optimize.ParamGrid;
import com.cosine.stock.domain.strategy.optimize.RobustSplit;
import com.cosine.stock.domain.strategy.optimize.WalkForwardFolds;
import com.alibaba.cola.exception.BizException;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.springframework.stereotype.Component;

/**
 * 策略参数优化/稳健验证编排（checkpoint §四十三-2，上游 optimizer.py +
 * robust_optimizer.py + walkforward.py 编排段 Java 原生移植）：共享面板
 * （BacktestMarketView 缓存 = 上游 prepare_matrix_optimization 的对等物——
 * 整窗 load 一次，段/折回测经 {@code request.range} 只读时间切片）+ 全网格
 * 逐组合回测（每组异常隔离：一段失败不拖垮整组）+ 稳健分排名 + 阶段二
 * Top-N 全窗 IS 细化（仅诊断不改排名）+ 滚动 walk-forward（IS 强制
 * position 模式堵前视泄漏、无效折 transparent skip 不混入聚合）。
 *
 * <p>纯本地引擎编排（零 Python 面）；composite/research_only 策略无参数
 * schema → fail-closed 拒绝（上游 walkforward 同语义）。进度/取消经回调缝
 * 注入（controller 侧虚拟线程 + cancel 注册表承载）。
 */
@Component
public class StrategyOptimizeExe {

    private final BacktestMarketView marketView;
    private final StrategyRegistry strategyRegistry;
    private final CompositeStrategyStore compositeStore;

    public StrategyOptimizeExe(BacktestMarketView marketView,
                               StrategyRegistry strategyRegistry,
                               CompositeStrategyStore compositeStore) {
        this.marketView = marketView;
        this.strategyRegistry = strategyRegistry;
        this.compositeStore = compositeStore;
    }

    // ── 配置 ────────────────────────────────────────────────────────── */

    /** 网格 spec 透传（controller 从 query JSON 解析为 GridSpec）。 */
    public record Sweep(Map<String, ParamGrid.GridSpec> grid) {
    }

    /** 优化/验证共享回测参数（上游 backtest_kwargs 白名单子集）。 */
    public record BtArgs(String matching, double feesPct, double slippageBps,
                         int maxPositions, double maxExposurePct, double initialCapital,
                         String mode, int holdingDays) {
    }

    /** 稳健优化配置（上游 RobustOptimizeConfig 对等，键子集=前端消费面）。 */
    public record RobustConfig(String strategyId, Map<String, ParamGrid.GridSpec> paramGrid,
                               String objective, String direction, int kSegments,
                               int minTradesTotal, int stage2TopN,
                               List<String> symbols, LocalDate start, LocalDate end,
                               Map<String, Object> baseParams, BtArgs bt) {
    }

    /** walk-forward 配置（上游 WalkForwardConfig 对等；minTradesOos 上游固定 10）。 */
    public record WalkForwardConfig(String strategyId, Map<String, ParamGrid.GridSpec> paramGrid,
                                    String objective, String direction, int trainDays,
                                    int testDays, int stepDays, int minTradesOos,
                                    List<String> symbols, LocalDate start, LocalDate end,
                                    Map<String, Object> baseParams, BtArgs bt) {
    }

    // ── preview ─────────────────────────────────────────────────────── */

    /** GET /api/backtest/optimize-robust/preview：K 段窗口预览 + warnings。 */
    public Map<String, Object> previewRobust(LocalDate start, LocalDate end, Integer kSegments) {
        int k = kSegments == null ? 4 : kSegments;
        List<Map<String, Object>> windows = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        try {
            for (RobustSplit.Window w : RobustSplit.splitValidationWindows(start, end, k)) {
                windows.add(windowEntry(w.start(), w.end()));
            }
        } catch (IllegalArgumentException e) {
            warnings.add(e.getMessage());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("k_segments", k);
        body.put("windows", windows);
        body.put("warnings", warnings);
        return body;
    }

    /** GET /api/backtest/walkforward/preview：fold 预览 + warnings。 */
    public Map<String, Object> previewWalkForward(LocalDate start, LocalDate end,
                                                  Integer trainDays, Integer testDays,
                                                  Integer stepDays) {
        int train = trainDays == null ? 252 : trainDays;
        int test = testDays == null ? 63 : testDays;
        int step = stepDays == null ? 63 : stepDays;
        List<Map<String, Object>> folds = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        try {
            for (WalkForwardFolds.Fold f : WalkForwardFolds.generateFolds(start, end, train, test, step)) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("index", f.index());
                e.put("train_start", f.trainStart().toString());
                e.put("train_end", f.trainEnd().toString());
                e.put("test_start", f.testStart().toString());
                e.put("test_end", f.testEnd().toString());
                folds.add(e);
            }
        } catch (IllegalArgumentException e) {
            warnings.add(e.getMessage());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("n_folds", folds.size());
        body.put("folds", folds);
        body.put("warnings", warnings);
        return body;
    }

    // ── robust 编排 ─────────────────────────────────────────────────── */

    /** 稳健优化主入口：全网格 × K 验证窗 → 稳健分排名 → 诊断 → 阶段二。 */
    public Map<String, Object> runRobust(RobustConfig cfg,
                                         Consumer<Map<String, Object>> progress,
                                         BooleanSupplier cancelled) {
        long t0 = System.nanoTime();
        OptimizerGuards.validatePrimaryObjective(cfg.objective());
        String direction = cfg.direction() != null ? cfg.direction()
                : ParamGrid.defaultDirection(cfg.objective());
        List<StrategyParam> schema = schemaOf(cfg.strategyId());
        List<Map<String, Object>> combos = ParamGrid.expandParamGrid(schema, cfg.paramGrid());
        List<RobustSplit.Window> windows =
                RobustSplit.splitValidationWindows(cfg.start(), cfg.end(), cfg.kSegments());

        // 共享面板：整窗 load 一次（BacktestMarketView 缓存），各段经 range 只读切片
        StrategyBacktestService.PanelData panel = marketView.load(
                cfg.symbols(), cfg.start(), cfg.end(), "stock");

        List<Map<String, Object>> rows = new ArrayList<>();
        Double bestScore = null;
        boolean cancelledFlag = false;
        int idx = 0;
        for (; idx < combos.size(); idx++) {
            if (cancelled.getAsBoolean()) {
                cancelledFlag = true;
                break;
            }
            Map<String, Object> combo = combos.get(idx);
            Map<String, Object> merged = mergeBase(cfg.baseParams(), combo);
            List<Double> oosValues = new ArrayList<>();
            List<Map<String, Object>> segStats = new ArrayList<>();
            long tradesTotal = 0;
            String error = null;
            for (RobustSplit.Window w : windows) {
                try {
                    SimResult res = runOnce(cfg.strategyId(), schema, merged, panel,
                            w.start(), w.end(), cfg.bt());
                    SimStats st = res.stats();
                    Double raw = statValue(st, cfg.objective());
                    oosValues.add(raw == null ? null
                            : ParamGrid.objectiveValue(k -> statValue(st, k),
                                    cfg.objective(), direction));
                    long nt = st.nTrades() == null ? 0 : st.nTrades();
                    tradesTotal += nt;
                    Map<String, Object> seg = new LinkedHashMap<>();
                    seg.put("start", w.start().toString());
                    seg.put("end", w.end().toString());
                    seg.put("objective_raw", raw);
                    seg.put("n_trades", st.nTrades());
                    seg.put("total_return", st.totalReturn());
                    seg.put("sharpe", st.sharpe());
                    seg.put("max_drawdown", st.maxDrawdown());
                    segStats.add(seg);
                } catch (RuntimeException e) {
                    // 单段异常隔离：一段失败不拖垮整组，该组记 error 参与展示但不得冠军
                    error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    break;
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("params", combo);
            if (error != null) {
                row.put("error", error);
                row.put("oos_values", oosValues);
                row.put("segments", segStats);
                row.put("trades_total", tradesTotal);
                row.put("disqualified", false);
            } else {
                RobustSplit.RobustScore sc = RobustSplit.robustScore(oosValues);
                boolean qualified = OptimizerGuards.tradesOk(tradesTotal, cfg.minTradesTotal());
                row.put("oos_values", oosValues);
                row.put("segments", segStats);
                row.put("trades_total", tradesTotal);
                row.put("disqualified", !qualified);
                row.put("disqualify_reason", qualified ? null
                        : "K 段合计交易数 " + tradesTotal + " < " + cfg.minTradesTotal());
                row.put("median", sc.median());
                row.put("worst", sc.worst());
                row.put("spread", sc.spread());
                row.put("score", sc.score());
                if (qualified && (bestScore == null || sc.score() > bestScore)) {
                    bestScore = sc.score();
                }
            }
            rows.add(row);
            if (progress != null) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("type", "robust_optimizer_progress");
                p.put("done", idx + 1);
                p.put("total", combos.size());
                p.put("best_score", bestScore);
                progress.accept(p);
            }
        }

        // 排序：合格组按稳健分降序 → 未达标组 → 错误组（透明垫底，不静默剔除）
        List<Map<String, Object>> ordered = new ArrayList<>();
        List<Map<String, Object>> dqRows = new ArrayList<>();
        List<Map<String, Object>> errRows = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (r.get("error") != null) {
                errRows.add(r);
            } else if (Boolean.TRUE.equals(r.get("disqualified"))) {
                dqRows.add(r);
            } else {
                ordered.add(r);
            }
        }
        ordered.sort(byScoreDesc());
        dqRows.sort(byScoreDesc());
        ordered.addAll(dqRows);
        ordered.addAll(errRows);
        for (int i = 0; i < ordered.size(); i++) {
            ordered.get(i).put("rank", i + 1);
        }

        // 阶段二：Top-N 全窗 IS 细化（仅诊断，不改排名）
        int stage2Evaluated = 0;
        if (cfg.stage2TopN() > 0 && !cancelledFlag) {
            List<Map<String, Object>> top = new ArrayList<>();
            for (Map<String, Object> r : ordered) {
                if (r.get("error") == null && !Boolean.TRUE.equals(r.get("disqualified"))) {
                    top.add(r);
                    if (top.size() >= cfg.stage2TopN()) {
                        break;
                    }
                }
            }
            for (Map<String, Object> row : top) {
                if (cancelled.getAsBoolean()) {
                    break;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> params = (Map<String, Object>) row.get("params");
                Map<String, Object> merged = mergeBase(cfg.baseParams(), params);
                try {
                    SimResult res = runOnce(cfg.strategyId(), schema, merged, panel,
                            cfg.start(), cfg.end(), cfg.bt());
                    SimStats st = res.stats();
                    Double raw = statValue(st, cfg.objective());
                    Double isNorm = raw == null ? null
                            : ParamGrid.objectiveValue(k -> statValue(st, k),
                                    cfg.objective(), direction);
                    Map<String, Object> isFull = new LinkedHashMap<>();
                    isFull.put("objective_raw", raw);
                    isFull.put("score_norm", isNorm);
                    isFull.put("n_trades", st.nTrades());
                    isFull.put("total_return", st.totalReturn());
                    row.put("is_full", isFull);
                    Object scoreObj = row.get("score");
                    if (isNorm != null && scoreObj instanceof Double score) {
                        double deg = isNorm - score;
                        row.put("degradation", deg);
                        row.put("degradation_pct", isNorm != 0 ? deg / Math.abs(isNorm) : null);
                    }
                } catch (RuntimeException e) {
                    row.put("is_full", Map.of("error", e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
                }
                stage2Evaluated++;
                if (progress != null) {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("type", "robust_optimizer_stage2");
                    p.put("done", stage2Evaluated);
                    p.put("total", top.size());
                    progress.accept(p);
                }
            }
        }

        Map<String, Object> bestRow = null;
        for (Map<String, Object> r : ordered) {
            if (r.get("error") == null && !Boolean.TRUE.equals(r.get("disqualified"))) {
                bestRow = r;
                break;
            }
        }
        Map<String, Object> convergence = RobustSplit.championConvergence(ordered,
                cfg.kSegments(), direction, cfg.objective(),
                r -> (Map<String, Object>) r.get("params"),
                r -> (List<Double>) r.get("oos_values"),
                r -> r.get("error") != null || Boolean.TRUE.equals(r.get("disqualified")));
        Map<String, Object> plateau = bestRow == null ? null
                : RobustSplit.neighborhoodPlateau(ordered,
                        (Map<String, Object>) bestRow.get("params"),
                        (Double) bestRow.get("score"),
                        r -> (Double) r.get("score"),
                        r -> r.get("error") != null || Boolean.TRUE.equals(r.get("disqualified")),
                        0.05);

        long completed = rows.stream().filter(r -> r.get("error") == null).count();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("objective", cfg.objective());
        body.put("direction", direction);
        body.put("k_segments", cfg.kSegments());
        body.put("windows", windows.stream().map(w -> {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("start", w.start().toString());
            e.put("end", w.end().toString());
            return e;
        }).toList());
        body.put("n_combinations", combos.size());
        body.put("n_completed", completed);
        body.put("min_trades_total", cfg.minTradesTotal());
        body.put("best_params", bestRow == null ? null : bestRow.get("params"));
        body.put("best_score", bestRow == null ? null : bestRow.get("score"));
        body.put("convergence", convergence);
        body.put("plateau", plateau);
        body.put("stage2", Map.of("top_n", cfg.stage2TopN(), "evaluated", stage2Evaluated));
        body.put("cancelled", cancelledFlag);
        body.put("elapsed_ms", (System.nanoTime() - t0) / 1_000_000L);
        body.put("results", ordered);
        return body;
    }

    // ── walk-forward 编排 ───────────────────────────────────────────── */

    /** 滚动 walk-forward 主入口：折内 IS 网格选参（强制 position）→ OOS 验证。 */
    public Map<String, Object> runWalkForward(WalkForwardConfig cfg,
                                              Consumer<Map<String, Object>> progress,
                                              BooleanSupplier cancelled) {
        long t0 = System.nanoTime();
        OptimizerGuards.validatePrimaryObjective(cfg.objective());
        String direction = cfg.direction() != null ? cfg.direction()
                : ParamGrid.defaultDirection(cfg.objective());
        List<StrategyParam> schema = schemaOf(cfg.strategyId());
        List<WalkForwardFolds.Fold> folds =
                WalkForwardFolds.generateFolds(cfg.start(), cfg.end(), cfg.trainDays(),
                        cfg.testDays(), cfg.stepDays());
        int nTotal = folds.size();
        // 共享面板：全折区间整窗 load 一次（跨折重叠段零重复扫盘——上游
        // shared matrix 同语义）
        StrategyBacktestService.PanelData panel = marketView.load(
                cfg.symbols(), cfg.start(), cfg.end(), "stock");

        List<Map<String, Object>> validRecords = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        int done = 0;
        for (WalkForwardFolds.Fold f : folds) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            Map<String, Object> base = new LinkedHashMap<>();
            base.put("index", f.index());
            base.put("train_start", f.trainStart().toString());
            base.put("train_end", f.trainEnd().toString());
            base.put("test_start", f.testStart().toString());
            base.put("test_end", f.testEnd().toString());
            done++;

            // 训练区间：网格优化选最优参数。IS 强制 position 模式——full 模式会让
            // 训练折未平仓持仓用 train_end 之后（即 OOS 区间）的真实 K 线平仓，
            // IS 分数被未来数据污染（上游 is_backtest_kwargs 同语义）。
            BtArgs isArgs = new BtArgs(cfg.bt().matching(), cfg.bt().feesPct(),
                    cfg.bt().slippageBps(), cfg.bt().maxPositions(), cfg.bt().maxExposurePct(),
                    cfg.bt().initialCapital(), "position", cfg.bt().holdingDays());
            Map<String, Object> bestParams = null;
            Double isScore = null;
            for (Map<String, Object> combo : ParamGrid.expandParamGrid(schema, cfg.paramGrid())) {
                if (cancelled.getAsBoolean()) {
                    break;
                }
                Map<String, Object> merged = mergeBase(cfg.baseParams(), combo);
                try {
                    SimResult res = runOnce(cfg.strategyId(), schema, merged, panel,
                            f.trainStart(), f.trainEnd(), isArgs);
                    double v = ParamGrid.objectiveValue(
                            k -> statValue(res.stats(), k), cfg.objective(), direction);
                    if (bestParams == null || v > isScore) {
                        bestParams = combo;
                        isScore = v;
                    }
                } catch (RuntimeException e) {
                    // 单组合异常隔离：跳过该组合，继续扫其余
                }
            }
            if (bestParams == null) {
                // 训练区间没优化出参数（全组失败/取消）→ 跳过，不用默认参数硬跑 OOS
                Map<String, Object> sk = new LinkedHashMap<>(base);
                sk.put("reason", "训练区间未优化出参数");
                skipped.add(sk);
                emit(progress, done, nTotal, f.index());
                continue;
            }

            // 测试区间：用最优参数做样本外回测（保留用户所选 mode）
            Map<String, Object> merged = mergeBase(cfg.baseParams(), bestParams);
            SimResult oos;
            try {
                oos = runOnce(cfg.strategyId(), schema, merged, panel,
                        f.testStart(), f.testEnd(), cfg.bt());
            } catch (RuntimeException e) {
                Map<String, Object> sk = new LinkedHashMap<>(base);
                sk.put("best_params", bestParams);
                sk.put("reason", "OOS 回测失败: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                skipped.add(sk);
                emit(progress, done, nTotal, f.index());
                continue;
            }
            // 交易数门槛（共享护栏）：少数几笔的 OOS 段统计意义不足
            Long oosTrades = oos.stats().nTrades();
            if (!OptimizerGuards.tradesOk(oosTrades, cfg.minTradesOos())) {
                Map<String, Object> sk = new LinkedHashMap<>(base);
                sk.put("best_params", bestParams);
                sk.put("reason", "OOS 交易数不足 (" + (oosTrades == null ? 0 : oosTrades)
                        + " < " + cfg.minTradesOos() + ")");
                skipped.add(sk);
                emit(progress, done, nTotal, f.index());
                continue;
            }
            Double oosObjective = statValue(oos.stats(), cfg.objective());
            Boolean oosDegraded = oosObjective == null || isScore == null ? null
                    : norm(oosObjective, direction) < norm(isScore, direction);
            Map<String, Object> rec = new LinkedHashMap<>(base);
            rec.put("best_params", bestParams);
            rec.put("is_score", isScore);
            rec.put("oos_objective", oosObjective);
            rec.put("oos_degraded", oosDegraded);
            rec.put("oos_stats", BacktestJobExe.statsPayload(oos.stats()));
            validRecords.add(rec);
            emit(progress, done, nTotal, f.index());
        }

        Map<String, Object> summary = WalkForwardFolds.aggregateOos(validRecords, direction,
                r -> (Integer) r.get("index"),
                r -> LocalDate.parse((String) r.get("test_end")),
                r -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> stats = (Map<String, Object>) r.get("oos_stats");
                    Object v = stats.get("total_return");
                    return v instanceof Number n ? n.doubleValue() : 0.0;
                },
                r -> (Double) r.get("is_score"),
                r -> (Double) r.get("oos_objective"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("objective", cfg.objective());
        body.put("direction", direction);
        body.put("n_folds", validRecords.size());
        body.put("n_skipped", skipped.size());
        body.put("n_planned_folds", nTotal);
        body.put("folds", validRecords);
        body.put("skipped", skipped);
        body.put("summary", summary);
        // shared_market_data / cache_telemetry 简化（前端不消费——contract 偏差记录）
        body.put("shared_market_data", true);
        body.put("elapsed_ms", (System.nanoTime() - t0) / 1_000_000L);
        return body;
    }

    // ── 内部件 ──────────────────────────────────────────────────────── */

    /** 参数 schema（composite/research_only fail-closed——无 schema 不可扫）。 */
    private List<StrategyParam> schemaOf(String strategyId) {
        if (compositeStore.find(strategyId).isPresent()) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "组合策略 '" + strategyId + "' 不支持参数优化（无独立参数 schema）");
        }
        BuiltinStrategy s = strategyRegistry.get(strategyId);   // 未知 id 抛 IllegalArgumentException
        return s.paramsSchema();
    }

    /** 单次回测（共享面板 + range 切片；上游 service.run 对等）。 */
    private SimResult runOnce(String strategyId, List<StrategyParam> schema,
                              Map<String, Object> mergedRaw,
                              StrategyBacktestService.PanelData panel,
                              LocalDate segStart, LocalDate segEnd, BtArgs bt) {
        StrategyParams sp = StrategyParams.of(schema, mergedRaw);
        StrategyBacktestService.StrategyBacktestRequest request =
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panel)
                        .registry(strategyRegistry)
                        .entryStrategies(strategyId)
                        .exitStrategies(strategyId)
                        .params(Map.of(strategyId, sp))
                        .range(new StrategyBacktestService.Range(segStart, segEnd))
                        .matcher(MatcherConfig.builder()
                                .matching(fill(bt.matching()))
                                .feesPct(bt.feesPct())
                                .slippageBps(bt.slippageBps())
                                .maxPositions(bt.maxPositions())
                                .maxExposurePct(bt.maxExposurePct())
                                .initialCapital(bt.initialCapital())
                                .maxHoldDays(bt.holdingDays())
                                .build())
                        .path("full".equalsIgnoreCase(bt.mode())
                                ? StrategyBacktestService.Path.INDEPENDENT
                                : StrategyBacktestService.Path.PORTFOLIO)
                        .build();
        return StrategyBacktestService.run(request);
    }

    /** 目标键 → SimStats 取值（11 主目标 + 退化键；未知键 null=最差）。 */
    static Double statValue(SimStats s, String key) {
        if (s == null) {
            return null;
        }
        return switch (key) {
            case "sortino" -> s.sortino();
            case "sharpe" -> s.sharpe();
            case "calmar" -> s.calmar();
            case "annual_return" -> s.annualReturn();
            case "total_return" -> s.totalReturn();
            case "profit_factor" -> s.profitFactor();
            case "max_drawdown" -> s.maxDrawdown();
            case "mc_maxdd_p50" -> s.mcMaxddP50();
            case "mc_maxdd_p95" -> s.mcMaxddP95();
            case "avg_pnl" -> s.avgPnl();
            case "median_pnl" -> s.medianPnl();
            case "win_rate" -> s.winRate();
            case "avg_holding_days" -> s.avgHoldingDays();
            default -> null;
        };
    }

    private static double norm(double v, String direction) {
        return "min".equals(direction) ? -v : v;
    }

    /** 撮合策略解析（BacktestJobExe.fill 同源；optimizer 缺省 open_t+1——上游
     * stream 端点 query 默认值同语义）。 */
    private static MatcherConfig.FillPolicy fill(String value) {
        if (value == null) {
            return MatcherConfig.FillPolicy.OPEN_T_PLUS_1;
        }
        return switch (value) {
            case "open_t+1" -> MatcherConfig.FillPolicy.OPEN_T_PLUS_1;
            default -> MatcherConfig.FillPolicy.CLOSE_T;
        };
    }

    private static Map<String, Object> mergeBase(Map<String, Object> base,
                                                 Map<String, Object> combo) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (base != null) {
            merged.putAll(base);
        }
        merged.putAll(combo);
        return merged;
    }

    private static java.util.Comparator<Map<String, Object>> byScoreDesc() {
        return java.util.Comparator.comparingDouble((Map<String, Object> r) -> {
            Object s = r.get("score");
            return s instanceof Double d ? d : Double.NEGATIVE_INFINITY;
        }).reversed();
    }

    private static void emit(Consumer<Map<String, Object>> progress, int done, int total,
                             int fold) {
        if (progress != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("type", "walkforward_progress");
            p.put("done", done);
            p.put("total", total);
            p.put("fold", fold);
            progress.accept(p);
        }
    }

    private static Map<String, Object> windowEntry(LocalDate start, LocalDate end) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("start", start.toString());
        e.put("end", end.toString());
        e.put("days", ChronoUnit.DAYS.between(start, end) + 1);
        return e;
    }
}
