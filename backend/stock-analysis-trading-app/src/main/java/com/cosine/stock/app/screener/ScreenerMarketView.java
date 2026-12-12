package com.cosine.stock.app.screener;

import com.cosine.stock.domain.indicator.DerivedIndicatorCalculator;
import com.cosine.stock.domain.indicator.DerivedIndicators;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicatorCalculator;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicatorCalculator;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 策略窗口视图（票 M2-07）：从 enriched Parquet 组装 {@link StrategyWindow}
 * ——与票06 golden 对拍完全同一条构造路径（StrategySignalsGoldenTest）：
 * enriched 15 列行 → {@link EnrichedRow#adjusted()} 前复权视图 →
 * （安全冗余的）{@link HaltDayFilter} → 三族指标计算器逐行 zip 成
 * {@link StrategyBar}（{@link TrendBasicIndicatorCalculator} +
 * {@link OscillatorVolatilityIndicatorCalculator} + 票 M4-04
 * {@link DerivedIndicatorCalculator}）。本类不另造第二套特征计算。
 *
 * <p>窗口语义：每标的仅含<b>有效 bar</b>（停牌/缺口日无行，shift 与滚动窗口
 * 按有效观测推进）；prefix 一律截到 as_of（含当日）。指标对「该标的本地全前缀」
 * 计算（TSP 全历史口径的工程截断同 {@code KlineDailyQryExe}：回看
 * {@link #LOOKBACK_DAYS} 个分区，EMA/Wilder 递推收敛后与全历史差异低于展示精度）。
 */
@Component
public class ScreenerMarketView {

    /**
     * 指标预热回看分区数（对齐 KlineDailyQryExe.INDICATOR_LOOKBACK_DAYS）：
     * 覆盖 ma60 预热 59 行 + 60 日收盘滚动新高 + momentum_60d 的窗口需求。
     */
    public static final int LOOKBACK_DAYS = 120;

    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetEnrichedRepository etfEnrichedRepository;

    public ScreenerMarketView(ParquetEnrichedRepository enrichedRepository,
                              @Qualifier("parquetEtfEnrichedRepository")
                              ParquetEnrichedRepository etfEnrichedRepository) {
        this.enrichedRepository = enrichedRepository;
        this.etfEnrichedRepository = etfEnrichedRepository;
    }

    /** 求值资产面 → enriched 仓储（stock 缺省；etf → kline_etf_enriched，§三十五）。 */
    private ParquetEnrichedRepository repo(String assetType) {
        return ScreenerStage1Exe.ASSET_ETF.equals(assetType)
                ? etfEnrichedRepository : enrichedRepository;
    }

    /** enriched 最新交易日（无任何落盘 → 空——冷启动降级判定）。 */
    public Optional<LocalDate> latestDate() {
        return latestDate(ScreenerStage1Exe.ASSET_STOCK);
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public Optional<LocalDate> latestDate(String assetType) {
        return Optional.ofNullable(repo(assetType).latestPartitionDate());
    }

    /**
     * 策略可选交易日升序（M154 对齐上游 /api/screener/trading-dates 的
     * {@code enriched_partition_dates} 侧）：enriched 分区日期（= 数据实际到达
     * 的交易日，休市日无分区天然排除）≤ 今天。上游还会把「今日盘中快照已到、
     * 分区未落盘」的当日并进可选集——本仓 enriched 分区是唯一数据面（无独立
     * 盘中快照缓存），今日分区落盘即自动入选，否则当日不可选，如实偏差。
     */
    public List<LocalDate> tradingDates(String assetType) {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        List<LocalDate> out = new ArrayList<>();
        for (LocalDate date : repo(assetType).partitionDatesDesc()) {
            if (!date.isAfter(today)) {
                out.add(date);
            }
        }
        Collections.reverse(out);
        return out;
    }

    /**
     * 加载候选标的截至 as_of 的窗口（symbol 升序返回；缺省个股面）。
     * 只含窗口内（≤ as_of、回看窗内）出现过行情的标的；as_of 当日无行（停牌/
     * 缺口）的标的<b>不出现在结果中</b>——评估日对齐由初筛候选（as_of 分区行）保证。
     */
    public Map<String, List<StrategyBar>> loadWindows(Iterable<String> symbols, LocalDate asOf) {
        return loadWindows(symbols, asOf, ScreenerStage1Exe.ASSET_STOCK);
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public Map<String, List<StrategyBar>> loadWindows(Iterable<String> symbols, LocalDate asOf,
                                                      String assetType) {
        Map<String, List<StrategyBar>> out = new TreeMap<>();
        // 分区一次性读入（读侧 per-symbol 接口会重复扫同一分区文件）
        Map<String, Map<LocalDate, EnrichedRow>> grid = new HashMap<>();
        for (String symbol : symbols) {
            grid.put(symbol, new TreeMap<>());
        }
        List<LocalDate> partitions = new ArrayList<>(repo(assetType).partitionDatesDesc());
        int scanned = 0;
        for (LocalDate date : partitions) {
            if (date.isAfter(asOf)) {
                continue;
            }
            if (scanned++ >= LOOKBACK_DAYS) {
                break;
            }
            for (EnrichedRow row : repo(assetType).readPartitionAll(date)) {
                Map<LocalDate, EnrichedRow> days = grid.get(row.symbol());
                if (days != null) {
                    days.put(row.date(), row);
                }
            }
        }
        for (Map.Entry<String, Map<LocalDate, EnrichedRow>> e : grid.entrySet()) {
            List<StrategyBar> bars = barsOf(e.getValue());
            if (!bars.isEmpty()) {
                out.put(e.getKey(), bars);
            }
        }
        return out;
    }

    /**
     * 全市场窗口（候选池 = enriched 当日分区全量标的）。返回值同
     * {@link #loadWindows(Iterable, LocalDate)}；池超大时上游应先初筛再精筛
     * （票07 编排保证精筛只见候选行）。
     */
    public Map<String, List<StrategyBar>> loadAllWindows(LocalDate asOf) {
        return loadAllWindows(asOf, ScreenerStage1Exe.ASSET_STOCK);
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public Map<String, List<StrategyBar>> loadAllWindows(LocalDate asOf, String assetType) {
        return loadWindows(
                repo(assetType).readPartitionAll(asOf).stream().map(EnrichedRow::symbol).toList(),
                asOf, assetType);
    }

    /**
     * 单标的 bar 序列（golden 路径）：adjusted 视图 → 停牌剔除（enriched 落盘侧
     * 已过滤，此处对直写种子数据冗余设防，语义同源）→ 三族计算器 zip。
     * 票 M4-03 起 public：回测装载视图（app/backtest BacktestMarketView）复用同一条
     * 构造路径（本类不另造第二套特征计算的红线同样约束回测面）。
     */
    public static List<StrategyBar> barsOf(Map<LocalDate, EnrichedRow> byDate) {
        if (byDate.isEmpty()) {
            return List.of();
        }
        List<KlineRow> adjusted = new ArrayList<>(byDate.size());
        List<EnrichedRow> rows = new ArrayList<>(byDate.size());
        for (EnrichedRow row : byDate.values()) {
            KlineRow adj = row.adjusted();
            if (HaltDayFilter.isHalted(adj)) {
                continue;
            }
            adjusted.add(adj);
            rows.add(row);
        }
        List<TrendBasicIndicators> trend = TrendBasicIndicatorCalculator.compute(adjusted);
        List<OscillatorVolatilityIndicators> oscillator =
                OscillatorVolatilityIndicatorCalculator.compute(adjusted);
        List<DerivedIndicators> derived = DerivedIndicatorCalculator.compute(adjusted);
        List<StrategyBar> bars = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            bars.add(new StrategyBar(rows.get(i), trend.get(i), oscillator.get(i),
                    derived.get(i)));
        }
        return bars;
    }

    /** 截到 as_of（含）的前缀窗口；bars 升序且末日 ≤ as_of。空序列/全量晚于 as_of → 空窗口（M139 契约锁实证的越界修复）。 */
    public static StrategyWindow prefixWindow(String symbol, List<StrategyBar> bars, LocalDate asOf) {
        int end = -1;
        for (int i = bars.size() - 1; i >= 0; i--) {
            if (!bars.get(i).date().isAfter(asOf)) {
                end = i;
                break;
            }
        }
        return new StrategyWindow(symbol, null, bars.subList(0, end + 1));
    }

    /**
     * 评估日对齐窗口（M139 Site 3：对齐不变量的唯一实现点）——前缀截断后要求
     * 窗口非空且末根 bar 日期恰为 as_of；不齐（停牌/数据未到）返回 {@code null}，
     * 调用方跳过（不告警不补零，评估日对齐纪律）。此前该谓词在 7 处调用点手写
     * （prefixWindow + latest().date().equals 双行），停牌/缺日家族缺陷
     * （M133/M137）正是落在这一谓词上——收进一处后语义漂移不可重犯。
     */
    public static StrategyWindow alignedWindow(String symbol, List<StrategyBar> bars,
                                               LocalDate asOf) {
        StrategyWindow window = prefixWindow(symbol, bars, asOf);
        if (window.isEmpty() || !window.latest().date().equals(asOf)) {
            return null;
        }
        return window;
    }
}
