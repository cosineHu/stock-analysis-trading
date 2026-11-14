package com.cosine.stock.app.screener;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.ScreenerRunExe.ScreenerRunResult;
import com.cosine.stock.app.screener.ScreenerStage1Exe.Stage1Result;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyRegistry;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 批量执行（票 M2-07，POST /api/screener/run_all）：strategy_ids 为 null =
 * 注册表全部<b>适用</b>策略 + 组合库全量组合（checkpoint §二十五：上游
 * engine.list_strategies 全量含 composite 同语义；research_only 的截面研究
 * 策略除外——其必填 scoring 映射无默认值，不构成可默认运行面；组合无
 * research_only 概念全量入批）；显式 strategy_ids 逐 id 解析（组合库先行、
 * 注册表兜底，未知 id fail-closed）。
 *
 * <p>执行模型：<b>单实例串行</b>——候选初筛与窗口装配只做一次（候选集对所有
 * 策略相同，装配结果作参数传入各策略评估）；逐策略在单工作线程上顺序评估；
 * <b>单策略超时防护</b>：每策略限时 {@code app.screener.strategy-timeout-ms}
 * （默认 30s），超时/异常<b>不拖垮也不级联</b>——该策略 summary 记 0 行，随后
 * <b>弃置当前 worker 并为剩余策略新建 executor</b>（避免僵任务占住唯一队列，
 * 后续健康策略各等满超时记假 0）。被弃置 worker 上的僵任务若事后自行完成并
 * 落快照，属无害方向（today_ever 并集语义容忍迟到快照）。评估为纯函数、无
 * 共享可变状态，不会污染后续策略。
 */
@Component
public class ScreenerRunAllExe {

    private final ScreenerStage1Exe stage1Exe;
    private final ScreenerRunExe runExe;
    private final StrategyRegistry registry;
    private final CompositeStrategyStore compositeStore;
    private final UserContextResolver userContext;
    private final long strategyTimeoutMs;

    public ScreenerRunAllExe(ScreenerStage1Exe stage1Exe,
                             ScreenerRunExe runExe,
                             StrategyRegistry registry,
                             CompositeStrategyStore compositeStore,
                             UserContextResolver userContext,
                             @Value("${app.screener.strategy-timeout-ms:30000}") long strategyTimeoutMs) {
        this.stage1Exe = stage1Exe;
        this.runExe = runExe;
        this.registry = registry;
        this.compositeStore = compositeStore;
        this.userContext = userContext;
        this.strategyTimeoutMs = strategyTimeoutMs;
    }

    /** 批量结果：as_of + 策略 → 运行结果（summary_only 由 controller 投影）。 */
    public record RunAllOutcome(String asOf, Map<String, ScreenerRunResult> results) {
    }

    /** 批量运行（includeRows=false 时 rows 置空以减小载荷，total 保留）。 */
    public RunAllOutcome runAll(LocalDate asOf, Collection<String> strategyIds, boolean includeRows) {
        // 用户上下文只能在请求线程解析（工作线程无 SecurityContext）
        long userId = userContext.currentUserId();
        Resolved targets = resolve(strategyIds);
        Stage1Result stage1 = stage1Exe.select(asOf, null);

        Map<String, ScreenerRunResult> results = new LinkedHashMap<>();
        if (!stage1.ready()) {
            String asOfText = stage1.asOf() == null ? null : stage1.asOf().toString();
            for (BuiltinStrategy strategy : targets.strategies()) {
                results.put(strategy.id(), new ScreenerRunResult(
                        asOfText, strategy.id(), List.of(), 0, 0L));
            }
            for (CompositeStrategy combo : targets.combos()) {
                results.put(combo.id(), new ScreenerRunResult(
                        asOfText, combo.id(), List.of(), 0, 0L));
            }
            return new RunAllOutcome(asOfText, results);
        }

        // 窗口只装配一次（候选集对所有策略相同）
        Map<String, List<StrategyBar>> windows =
                new HashMap<>(runExe.windowsForBatch(stage1));
        ExecutorService worker = newWorker();
        try {
            for (BuiltinStrategy strategy : targets.strategies()) {
                Future<ScreenerRunResult> future = worker.submit(
                        () -> runExe.runPreset(strategy, stage1, windows, userId));
                ScreenerRunResult result;
                try {
                    result = future.get(strategyTimeoutMs, TimeUnit.MILLISECONDS);
                    if (!includeRows) {
                        result = new ScreenerRunResult(result.asOf(), result.strategy(),
                                List.of(), result.total(), result.elapsedMs());
                    }
                } catch (TimeoutException | ExecutionException e) {
                    // 弃置可能僵死的 worker，为剩余策略新建 executor（超时不级联）；
                    // 僵任务事后落快照无害（today_ever 并集容忍迟到快照）
                    future.cancel(true);
                    worker.shutdownNow();
                    worker = newWorker();
                    result = summaryZero(stage1, strategy.id());
                }
                results.put(strategy.id(), result);
            }
            // 组合环（checkpoint §二十五）：与 builtin 同一超时纪律——组合评估
            // 是多子策略串行叠加，超时弃置语义完全一致
            for (CompositeStrategy combo : targets.combos()) {
                Future<ScreenerRunResult> future = worker.submit(
                        () -> runExe.runCompositeForBatch(combo, stage1, windows, userId));
                ScreenerRunResult result;
                try {
                    result = future.get(strategyTimeoutMs, TimeUnit.MILLISECONDS);
                    if (!includeRows) {
                        result = new ScreenerRunResult(result.asOf(), result.strategy(),
                                List.of(), result.total(), result.elapsedMs());
                    }
                } catch (TimeoutException | ExecutionException e) {
                    future.cancel(true);
                    worker.shutdownNow();
                    worker = newWorker();
                    result = summaryZero(stage1, combo.id());
                }
                results.put(combo.id(), result);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("screener run_all interrupted", e);
        } finally {
            worker.shutdownNow();
        }
        return new RunAllOutcome(stage1.asOf().toString(), results);
    }

    /** 超时/失败不拖垮批次：summary 记 0 继续。 */
    private ScreenerRunResult summaryZero(Stage1Result stage1, String id) {
        return new ScreenerRunResult(stage1.asOf().toString(), id, List.of(), 0, 0L);
    }

    private static ExecutorService newWorker() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "screener-run-all");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 批量目标：builtin 策略 + 组合两条清单（checkpoint §二十五）。 */
    private record Resolved(List<BuiltinStrategy> strategies, List<CompositeStrategy> combos) {
    }

    /** 目标解析：null/空 = 全部非研究策略 + 组合库全量；显式 id 组合库先行、
     * 注册表兜底；未知 id fail-closed。 */
    private Resolved resolve(Collection<String> strategyIds) {
        if (strategyIds == null || strategyIds.isEmpty()) {
            List<BuiltinStrategy> applicable = new ArrayList<>();
            for (BuiltinStrategy strategy : registry.all()) {
                if (strategy instanceof CrossSectionalStrategy) {
                    continue;   // research_only：无默认参数不适用批量运行
                }
                applicable.add(strategy);
            }
            return new Resolved(applicable, compositeStore.list());
        }
        List<BuiltinStrategy> picked = new ArrayList<>();
        List<CompositeStrategy> combos = new ArrayList<>();
        for (String id : strategyIds) {
            var combo = compositeStore.find(id);
            if (combo.isPresent()) {
                combos.add(combo.get());
                continue;
            }
            picked.add(registry.find(id)
                    .orElseThrow(() -> new BizException("SCREENER-001", "unknown strategy id: " + id)));
        }
        return new Resolved(picked, combos);
    }
}
