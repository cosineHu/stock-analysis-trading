package com.cosine.stock.app.backtest;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.domain.backtest.PanelCache;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.strategy.optimize.ParamGrid;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 优化/稳健验证编排（§四十三-2）：robust 全网格 × K 段稳健分排名 + 收敛/高原
 * 诊断 + 阶段二全窗细化；walk-forward 折内 IS 选参 → OOS 验证 + 聚合；composite
 * 拒绝、preview 边界。种子 = 42 交易日连板周期序列（consecutive_limit_ups
 * min_boards ∈ {1,2} 网格——FlowTest 同款信号面）。
 */
class StrategyOptimizeExeTest {

    @TempDir
    java.nio.file.Path dir;

    static final LocalDate FIRST = LocalDate.of(2026, 6, 1);
    static final int N_DAYS = 42;   // ≥ 2×14（K=2 段最短自然日下限）
    static final String SYMBOL = "600001.SH";

    private StrategyOptimizeExe rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetEnrichedRepository stock =
                new ParquetEnrichedRepository(props.getDir());
        ParquetEnrichedRepository etf =
                new ParquetEnrichedRepository(props.getDir(), "kline_etf_enriched");
        BacktestMarketView view = new BacktestMarketView(stock, etf,
                new BackwardAdjustmentFactors(
                        new com.cosine.stock.infrastructure.storage.market
                                .ParquetAdjFactorRepository(props.getDir()),
                        new com.cosine.stock.infrastructure.storage.market
                                .ParquetAdjFactorRepository(props.getDir(), "adj_factor_etf")),
                new PanelCache<>(4, 180_000L));
        return new StrategyOptimizeExe(view,
                com.cosine.stock.domain.strategy.StrategyRegistry.withBuiltinDefaults(),
                new CompositeStrategyStore(props));
    }

    /** 42 日种子：i%4==0 → 普通日（streak 0）；否则 streak=i%4（1/2/3 板循环），
     * 连板日 close 按涨停链递增。两段（各 21 日）均含 1/2/3 板。 */
    private void seed() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetEnrichedRepository repo = new ParquetEnrichedRepository(props.getDir());
        List<EnrichedRow> rows = new ArrayList<>();
        double close = 10.0;
        for (int i = 0; i < N_DAYS; i++) {
            LocalDate date = FIRST.plusDays(i);
            int streak = i % 4 == 0 ? 0 : i % 4;
            close = streak > 0 ? close * 1.10 : 10.0 * (1 + (i % 7) * 0.01);
            double high = streak > 0 ? close : close * 1.01;
            KlineRow raw = new KlineRow(SYMBOL, date, close * 0.995, high,
                    close * 0.99, close, 1_000_000.0 + i * 1000.0, 8e8 + i * 1e5);
            rows.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(streak, 0))
                    .turnoverRate(5.0)
                    .build());
        }
        repo.upsert(rows);
    }

    private static Map<String, ParamGrid.GridSpec> grid(String id, List<Long> values) {
        return Map.of(id, new ParamGrid.GridSpec.Values(new ArrayList<>(values)));
    }

    private StrategyOptimizeExe.RobustConfig robustConfig(
            Map<String, ParamGrid.GridSpec> grid, int k) {
        return new StrategyOptimizeExe.RobustConfig("consecutive_limit_ups", grid,
                "total_return", null, k, 0, 20,
                List.of(SYMBOL), FIRST, FIRST.plusDays(N_DAYS - 1L),
                Map.of(),
                new StrategyOptimizeExe.BtArgs("open_t+1", 0.0002, 5.0, 10, 1.0,
                        1_000_000.0, "position", 5));
    }

    @Test
    void previewSplitsWindowsAndWarnsOnShortSpan() {
        StrategyOptimizeExe exe = rig();
        Map<String, Object> ok = exe.previewRobust(FIRST, FIRST.plusDays(99), 3);
        assertThat(ok.get("k_segments")).isEqualTo(3);
        assertThat((List<?>) ok.get("windows")).hasSize(3);
        assertThat((List<?>) ok.get("warnings")).isEmpty();

        Map<String, Object> short_ = exe.previewRobust(FIRST, FIRST.plusDays(20), 4);
        assertThat((List<?>) short_.get("windows")).isEmpty();
        assertThat((List<?>) short_.get("warnings")).isNotEmpty();   // 21 天切不出 4×14

        Map<String, Object> wf = exe.previewWalkForward(FIRST, FIRST.plusDays(400), null, null, null);
        // 401 天 / (252+63=315) → 1 折（step 63：第二折 test 超界）
        assertThat((int) wf.get("n_folds")).isGreaterThanOrEqualTo(1);
        assertThat((List<?>) wf.get("folds")).hasSize((int) wf.get("n_folds"));
    }

    @Test
    void robustSweepsGridRanksAndDiagnoses() {
        seed();
        StrategyOptimizeExe exe = rig();
        List<Map<String, Object>> progress = new CopyOnWriteArrayList<>(); // 并发 worker 发射，需线程安全
        Map<String, Object> result = exe.runRobust(
                robustConfig(grid("min_boards", List.of(1L, 2L)), 2),
                progress::add, () -> false);

        // 结果装配键形（前端 RobustResult 消费面）
        assertThat(result.get("objective")).isEqualTo("total_return");
        assertThat(result.get("direction")).isEqualTo("max");
        assertThat(result.get("k_segments")).isEqualTo(2);
        assertThat(result.get("n_combinations")).isEqualTo(2);
        assertThat(((Number) result.get("n_completed")).intValue()).isEqualTo(2);
        assertThat(result.get("best_params")).isNotNull();
        assertThat((double) result.get("best_score")).isFinite();
        assertThat((List<?>) result.get("results")).hasSize(2);

        // 排名：rank 1..2，合格行在前
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) result.get("results");
        assertThat(results.get(0).get("rank")).isEqualTo(1);
        assertThat(results.get(1).get("rank")).isEqualTo(2);
        assertThat(results.get(0).get("error")).isNull();
        // 每行段统计完整
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> segs =
                (List<Map<String, Object>>) results.get(0).get("segments");
        assertThat(segs).hasSize(2);
        assertThat(segs.get(0).get("objective_raw")).isNotNull();

        // 诊断（免费：阶段一得分矩阵）
        @SuppressWarnings("unchecked")
        Map<String, Object> convergence = (Map<String, Object>) result.get("convergence");
        assertThat((String) convergence.get("label")).isIn("unanimous", "majority", "scattered");
        assertThat(result.get("plateau")).isNotNull();   // 2 组合网格冠军有 1 步邻居

        // 阶段二：Top-20 全窗细化（min_trades_total=0 → 全合格 → 2 组全细化）
        @SuppressWarnings("unchecked")
        Map<String, Object> stage2 = (Map<String, Object>) result.get("stage2");
        assertThat((int) stage2.get("evaluated")).isEqualTo(2);
        assertThat(results.get(0).get("is_full")).isNotNull();

        // 进度事件：type/done/total/best_score
        assertThat(progress).isNotEmpty();
        assertThat(progress.get(0).get("type")).isEqualTo("robust_optimizer_progress");
        assertThat(progress.get(progress.size() - 1).get("type"))
                .isEqualTo("robust_optimizer_stage2");
        assertThat(progress.stream()
                .filter(p -> "robust_optimizer_progress".equals(p.get("type"))).count())
                .isEqualTo(2);
    }

    @Test
    void walkForwardRunsFoldsAndAggregates() {
        seed();
        StrategyOptimizeExe exe = rig();
        List<Map<String, Object>> progress = new CopyOnWriteArrayList<>(); // 并发 worker 发射，需线程安全
        StrategyOptimizeExe.WalkForwardConfig cfg = new StrategyOptimizeExe.WalkForwardConfig(
                "consecutive_limit_ups", grid("min_boards", List.of(1L, 2L)),
                "total_return", null, 10, 5, 10, 0,
                List.of(SYMBOL), FIRST, FIRST.plusDays(N_DAYS - 1L),
                Map.of(),
                new StrategyOptimizeExe.BtArgs("open_t+1", 0.0002, 5.0, 10, 1.0,
                        1_000_000.0, "position", 5));
        Map<String, Object> result = exe.runWalkForward(cfg, progress::add, () -> false);

        // 键形（前端 WalkForwardResult 消费面）；min_trades_oos=0 → 无除名 → 全折有效
        assertThat(result.get("objective")).isEqualTo("total_return");
        assertThat((int) result.get("n_planned_folds")).isGreaterThanOrEqualTo(1);
        assertThat((int) result.get("n_folds")).isEqualTo((int) result.get("n_planned_folds"));
        assertThat((int) result.get("n_skipped")).isEqualTo(0);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> folds = (List<Map<String, Object>>) result.get("folds");
        if ((int) result.get("n_folds") > 0) {
            Map<String, Object> f0 = folds.get(0);
            assertThat(f0.get("best_params")).isNotNull();
            assertThat((double) f0.get("is_score")).isFinite();
            assertThat(f0.get("oos_objective")).isNotNull();
            assertThat(f0.get("oos_degraded")).isNotNull();
            @SuppressWarnings("unchecked")
            Map<String, Object> oosStats = (Map<String, Object>) f0.get("oos_stats");
            assertThat(oosStats.get("total_return")).isNotNull();   // statsPayload snake 键
        }
        // 泄漏隔断：每折 test_start = train_end + 1
        for (Map<String, Object> f : folds) {
            LocalDate trainEnd = LocalDate.parse((String) f.get("train_end"));
            LocalDate testStart = LocalDate.parse((String) f.get("test_start"));
            assertThat(testStart).isEqualTo(trainEnd.plusDays(1));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) result.get("summary");
        assertThat(summary.get("n_folds")).isEqualTo(result.get("n_folds"));
        // 进度事件
        assertThat(progress.get(progress.size() - 1).get("type"))
                .isEqualTo("walkforward_progress");
    }

    @Test
    void compositeStrategyRejectedFailClosed() {
        StrategyOptimizeExe exe = rig();
        // composite id 不在 registry——先经 compositeStore 检查拒绝
        assertThatThrownBy(() -> exe.runRobust(
                new StrategyOptimizeExe.RobustConfig("nonexistent_strategy",
                        grid("min_boards", List.of(1L)), "total_return", null, 2, 0, 20,
                        List.of(SYMBOL), FIRST, FIRST.plusDays(N_DAYS - 1L),
                        Map.of(), new StrategyOptimizeExe.BtArgs(
                                "open_t+1", 0.0002, 5.0, 10, 1.0, 1_000_000.0, "position", 5)),
                null, () -> false))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void cancelStopsSweepWithPartialResult() {
        seed();
        StrategyOptimizeExe exe = rig();
        AtomicInteger calls = new AtomicInteger();
        Map<String, Object> result = exe.runRobust(
                robustConfig(grid("min_boards", List.of(1L, 2L)), 2),
                null,
                () -> calls.incrementAndGet() > 0);   // 首查即取消
        assertThat(result.get("cancelled")).isEqualTo(true);
        assertThat((List<?>) result.get("results")).hasSize(0);   // 组合循环首查退出
        // 阶段二被取消跳过
        @SuppressWarnings("unchecked")
        Map<String, Object> stage2 = (Map<String, Object>) result.get("stage2");
        assertThat((int) stage2.get("evaluated")).isEqualTo(0);
    }

    /** P1 并发验收（checkpoint 补记·九）：6 值网格让并发真发生；parallelism=1
     * 与 =4 两次全跑，结果按 rank 逐键一致（确定性引擎 + idx 装配 + 平分保持
     * idx 序 ⇒ 并行不改变任何输出键值）。 */
    @Test
    void parallelSweepMatchesSerialByKey() {
        seed();
        Map<String, ParamGrid.GridSpec> grid6 = Map.of("min_boards",
                new ParamGrid.GridSpec.Values(
                        new ArrayList<>(List.of(1L, 2L, 3L, 4L, 5L, 6L))));
        StrategyOptimizeExe exe = rig();
        Map<String, Object> serial = runSweep(exe, grid6, 1);
        Map<String, Object> parallel = runSweep(exe, grid6, 4);

        assertThat(((Number) serial.get("n_combinations")).intValue()).isEqualTo(6);
        assertThat(((Number) parallel.get("n_combinations")).intValue()).isEqualTo(6);
        assertThat(((Number) parallel.get("n_completed")).intValue())
                .isEqualTo(((Number) serial.get("n_completed")).intValue());
        List<Map<String, Object>> a = results(serial);
        List<Map<String, Object>> b = results(parallel);
        assertThat(b).hasSameSizeAs(a);
        for (int i = 0; i < a.size(); i++) {
            Map<String, Object> ra = a.get(i);
            Map<String, Object> rb = b.get(i);
            assertThat(rb.get("rank")).as("rank@" + i).isEqualTo(ra.get("rank"));
            assertThat(rb.get("params")).as("params@" + i).isEqualTo(ra.get("params"));
            assertThat((Double) rb.get("score")).as("score@" + i)
                    .isEqualTo((Double) ra.get("score"));
            assertThat((Double) rb.get("median")).as("median@" + i)
                    .isEqualTo((Double) ra.get("median"));
            assertThat(rb.get("trades_total")).as("trades@" + i)
                    .isEqualTo(ra.get("trades_total"));
            assertThat((List<?>) rb.get("oos_values")).as("oos@" + i)
                    .isEqualTo((List<?>) ra.get("oos_values"));
            assertThat((List<?>) rb.get("segments")).as("segments@" + i)
                    .isEqualTo((List<?>) ra.get("segments"));
        }
    }

    /** walk-forward 折内 IS 扫描并发化对照：parallelism=1 vs 4 的 best_params/
     * is_score/oos 逐折一致（平分 tiebreak=低 comboIdx，与串行严格 > 首见一致）。 */
    @Test
    void walkForwardIsSweepParallelMatchesSerial() {
        seed();
        Map<String, ParamGrid.GridSpec> grid6 = Map.of("min_boards",
                new ParamGrid.GridSpec.Values(
                        new ArrayList<>(List.of(1L, 2L, 3L, 4L, 5L, 6L))));
        StrategyOptimizeExe exe = rig();
        Map<String, Object> serial = runWf(exe, grid6, 1);
        Map<String, Object> parallel = runWf(exe, grid6, 4);

        assertThat((int) parallel.get("n_folds")).isEqualTo((int) serial.get("n_folds"));
        assertThat((int) parallel.get("n_skipped")).isEqualTo((int) serial.get("n_skipped"));
        List<Map<String, Object>> a = folds(serial);
        List<Map<String, Object>> b = folds(parallel);
        assertThat(b).hasSameSizeAs(a);
        for (int i = 0; i < a.size(); i++) {
            assertThat(b.get(i).get("best_params")).as("best@" + i)
                    .isEqualTo(a.get(i).get("best_params"));
            assertThat((Double) b.get(i).get("is_score")).as("is@" + i)
                    .isEqualTo((Double) a.get(i).get("is_score"));
            assertThat(b.get(i).get("oos_degraded")).as("deg@" + i)
                    .isEqualTo(a.get(i).get("oos_degraded"));
        }
    }

    private Map<String, Object> runSweep(StrategyOptimizeExe exe,
                                         Map<String, ParamGrid.GridSpec> grid, int parallelism) {
        System.setProperty("optimizer.sweep.parallelism", String.valueOf(parallelism));
        try {
            return exe.runRobust(robustConfig(grid, 2), null, () -> false);
        } finally {
            System.clearProperty("optimizer.sweep.parallelism");
        }
    }

    private Map<String, Object> runWf(StrategyOptimizeExe exe,
                                      Map<String, ParamGrid.GridSpec> grid, int parallelism) {
        System.setProperty("optimizer.sweep.parallelism", String.valueOf(parallelism));
        try {
            StrategyOptimizeExe.WalkForwardConfig cfg =
                    new StrategyOptimizeExe.WalkForwardConfig(
                            "consecutive_limit_ups", grid, "total_return", null,
                            10, 5, 10, 0,
                            List.of(SYMBOL), FIRST, FIRST.plusDays(N_DAYS - 1L),
                            Map.of(),
                            new StrategyOptimizeExe.BtArgs("open_t+1", 0.0002, 5.0, 10,
                                    1.0, 1_000_000.0, "position", 5));
            return exe.runWalkForward(cfg, null, () -> false);
        } finally {
            System.clearProperty("optimizer.sweep.parallelism");
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> results(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("results");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> folds(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("folds");
    }
}
