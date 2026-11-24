package com.cosine.stock.app.market.executor;

import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.indicator.OverviewWindowCalculator;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.springframework.stereotype.Component;

/**
 * 市场总览的滚动窗口统计装配（M129）：60 日新高/新低与 5 日量比族。
 *
 * <p>为什么单独成类：这些值需要 60 个有效收盘/5 个前置成交量，属<b>窗口</b>
 * 语义，与同日的横截面聚合（breadth/tiers/boards）不同源；单拎出来才能用
 * 临时目录仓库做无容器单测。
 *
 * <p>口径逐条对齐上游 app/services/market_overview_builder.py（baseline 见
 * checkpoint）：
 * <ul>
 *   <li>new_high：close ≥ high_60d（60 日<b>收盘</b>滚动最大，含当日）——上游
 *       {@code signal_n_day_high or close >= high_60d} 的第二个子句。本仓策略
 *       信号列不在总览装配面内，故只走子句二（上游在无信号列时同式）；</li>
 *   <li>new_low：close ≤ low_60d；</li>
 *   <li>avg_vol_ratio：非空 vol_ratio_5d 的算术均值，全缺时上游取 1（常量默认，
 *       非本仓补零）；</li>
 *   <li>high_vol_ratio：vol_ratio_5d ≥ 1.5 的家数（调用方按 live 总数折算百分比）。</li>
 * </ul>
 *
 * <p>不另造特征公式：窗口行经 {@link HaltDayFilter} 后逐行喂
 * {@link DerivedIndicatorCalculator} / {@link TrendBasicIndicatorCalculator}
 * 的<b>增量态</b>（与 ScreenerMarketView 的全量 compute 同一算术，增量不变量
 * 测试锁定），取每标的最后一行。回看深度直接引用
 * {@link ScreenerMarketView#LOOKBACK_DAYS}——高于 60 只为覆盖停牌缺口，改小会
 * 让长期停牌股的高/低 60 日提前判 null。
 *
 * <p>成本与缓存：默认 asOf 要读 ≤120 个 enriched 分区（本机实测约 3.2 s），
 * 而总览是高频端点——按 asOf 缓存 10 分钟（≤4 条，超出清空），数据面更新
 * （盘后管道重算分区）最迟 10 分钟内可见。同一分区的 live 集由分区行确定性
 * 导出，故缓存键只需 asOf。
 */
@Component
public class MarketWindowStatsExe {

    /** 回看分区数（= 策略窗口视图同一深度：60 个有效行 + 停牌缺口余量）。 */
    public static final int WINDOW_DAYS = ScreenerMarketView.LOOKBACK_DAYS;
    /** 窗口统计缓存有效期（毫秒）。 */
    static final long CACHE_TTL_MILLIS = 10 * 60_000L;
    /** 缓存条目上限（默认 asOf + 少量历史 asOf；超出整体清空）。 */
    static final int CACHE_LIMIT = 4;
    /** 放量阈值（vol_ratio_5d ≥ 1.5，上游 high_vol_pct 同式）。 */
    public static final double HIGH_VOL_RATIO = 1.5;

    /** 窗口统计结果；{@code total} 不在此（调用方持有 live 总数）。 */
    public record WindowStats(int newHigh, int newLow, int volRatioCount,
                              int highVolRatioCount, double avgVolRatio) {

        /** 空窗口/无标的：与上游无数据分支同形（家数 0、均量比 1）。 */
        public static WindowStats empty() {
            return new WindowStats(0, 0, 0, 0, 1.0);
        }
    }

    private record Cached(WindowStats stats, long atMillis) {}

    private final ParquetEnrichedRepository enriched;
    private final Map<LocalDate, Cached> cache = new ConcurrentHashMap<>();
    /** 分区并行读取（纯阻塞 I/O；虚拟线程不占平台线程）。 */
    private final ExecutorService readExecutor =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("ov-window-read-", 0).factory());
    /** 按标的并行推进窗口（纯 CPU；同样用虚拟线程，任务粒度 = 单标的全窗口）。 */
    private final ExecutorService calcExecutor =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("ov-window-calc-", 0).factory());

    public MarketWindowStatsExe(ParquetEnrichedRepository enriched) {
        this.enriched = enriched;
    }

    /**
     * 截至 {@code asOf} 的窗口统计，仅统计 {@code liveSymbols}（当日活跃标的）。
     *
     * @param asOf        评估日（须已有分区；null → {@link WindowStats#empty()}）
     * @param liveSymbols 当日活跃标的集合（总览 live 口径）
     */
    public WindowStats stats(LocalDate asOf, Set<String> liveSymbols) {
        if (asOf == null || liveSymbols == null || liveSymbols.isEmpty()) {
            return WindowStats.empty();
        }
        Cached hit = cache.get(asOf);
        long now = System.currentTimeMillis();
        if (hit != null && now - hit.atMillis() < CACHE_TTL_MILLIS) {
            return hit.stats();
        }
        WindowStats computed = compute(asOf, liveSymbols);
        if (cache.size() >= CACHE_LIMIT) {
            cache.clear();
        }
        cache.put(asOf, new Cached(computed, now));
        return computed;
    }

    private WindowStats compute(LocalDate asOf, Set<String> liveSymbols) {
        List<LocalDate> window = new ArrayList<>();
        for (LocalDate d : enriched.partitionDatesDesc()) {
            if (d.isAfter(asOf)) {
                continue;
            }
            window.add(d);
            if (window.size() >= WINDOW_DAYS) {
                break;
            }
        }
        if (window.isEmpty()) {
            return WindowStats.empty();
        }
        window.sort(null);

        // 分区读取并行（纯 I/O + avro 解码，互不依赖）；逐标的推进必须按 date 升序
        // 串行（滚动窗口语义），但标的之间完全独立 → 按标的分片并行推进。
        List<List<EnrichedRow>> partitions = readPartitions(window);

        // 按 symbol 归并成有序序列（分区已升序，故 append 顺序即 date 升序）
        Map<String, List<KlineRow>> bySymbol = new HashMap<>();
        for (List<EnrichedRow> rows : partitions) {
            for (EnrichedRow row : rows) {
                if (!liveSymbols.contains(row.symbol())) {
                    continue;
                }
                KlineRow bar = row.adjusted();
                if (HaltDayFilter.isHalted(bar)) {
                    continue;
                }
                bySymbol.computeIfAbsent(row.symbol(), s -> new ArrayList<>()).add(bar);
            }
        }

        // 每标的三列独立推进（OverviewWindowCalculator：只算 60 收盘极值 + 5 日量比，
        // 全族计算器会顺带算 EMA×5/动量×5/波动/均线×5，总览不用白付成本）
        record SymbolStats(Double close, boolean hasAsOfBar,
                           OverviewWindowCalculator.Stats stats) {}
        Map<String, SymbolStats> perSymbol = new ConcurrentHashMap<>();
        List<Future<?>> tasks = new ArrayList<>(bySymbol.size());
        for (var entry : bySymbol.entrySet()) {
            List<KlineRow> bars = entry.getValue();
            tasks.add(calcExecutor.submit(() -> {
                OverviewWindowCalculator.State state = OverviewWindowCalculator.newState();
                OverviewWindowCalculator.Stats last = null;
                for (KlineRow bar : bars) {
                    last = OverviewWindowCalculator.append(state, bar);
                }
                if (last != null) {
                    KlineRow tail = bars.get(bars.size() - 1);
                    perSymbol.put(entry.getKey(),
                            new SymbolStats(tail.close(), asOf.equals(tail.date()), last));
                }
            }));
        }
        for (Future<?> task : tasks) {
            try {
                task.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                tasks.forEach(t -> t.cancel(true));
                throw new IllegalStateException("窗口统计被中断", e);
            } catch (ExecutionException e) {
                tasks.forEach(t -> t.cancel(true));
                throw new IllegalStateException("窗口统计失败", e.getCause());
            }
        }

        int newHigh = 0;
        int newLow = 0;
        int volRatioCount = 0;
        int highVolRatioCount = 0;
        double volRatioSum = 0;
        for (String symbol : liveSymbols) {
            SymbolStats entry = perSymbol.get(symbol);
            // 当日无有效 bar（停牌/缺口）→ 该标的不参与（上游无 bar 即无 high_60d）
            if (entry == null || !entry.hasAsOfBar()) {
                continue;
            }
            double close = entry.close();
            if (entry.stats().high60d() != null && close >= entry.stats().high60d()) {
                newHigh++;
            }
            if (entry.stats().low60d() != null && close <= entry.stats().low60d()) {
                newLow++;
            }
            Double ratio = entry.stats().volRatio5d();
            if (ratio != null) {
                volRatioCount++;
                volRatioSum += ratio;
                if (ratio >= HIGH_VOL_RATIO) {
                    highVolRatioCount++;
                }
            }
        }
        double avg = volRatioCount == 0 ? 1.0 : volRatioSum / volRatioCount;
        return new WindowStats(newHigh, newLow, volRatioCount, highVolRatioCount, avg);
    }

    /**
     * 并行读分区（顺序与 {@code dates} 一致）。
     *
     * <p>读盘是这条链路的瓶颈（120 分区 ≈ 1.9 s，指标推进 ≈ 1.3 s），且每个分区
     * 文件互不依赖 → 并发读。用虚拟线程（本仓既有范式，见 ResearchSessionExe）：
     * 任务全是阻塞 I/O，虚拟线程不占平台线程。任一分区读失败 → 整次计算抛出
     * （不静默降级成「少几天窗口」，那会让新高/新低悄悄算错）。
     */
    private List<List<EnrichedRow>> readPartitions(List<LocalDate> dates) {
        if (dates.size() == 1) {
            return List.of(enriched.readPartitionAll(dates.get(0)));
        }
        List<Future<List<EnrichedRow>>> futures = new ArrayList<>(dates.size());
        for (LocalDate date : dates) {
            futures.add(readExecutor.submit(() -> enriched.readPartitionAll(date)));
        }
        List<List<EnrichedRow>> out = new ArrayList<>(dates.size());
        try {
            for (Future<List<EnrichedRow>> future : futures) {
                out.add(future.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            futures.forEach(f -> f.cancel(true));
            throw new IllegalStateException("enriched 分区并行读取被中断", e);
        } catch (ExecutionException e) {
            futures.forEach(f -> f.cancel(true));
            throw new IllegalStateException("enriched 分区读取失败", e.getCause());
        }
        return out;
    }
}
