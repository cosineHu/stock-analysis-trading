package com.cosine.stock.app.factor;

import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 因子检验面板装载（票 M4-07）：enriched 分区 → 全历史窗 {@link FactorMatrix}。
 *
 * <p><b>全历史窗（票05 trial 的 120 分区局限收口）</b>：ScreenerMarketView/
 * BacktestMarketView 的指标回看 {@code LOOKBACK_DAYS=120} 分区截断对检验面
 * 不够——position_240d/distance_to_high_240d/momentum_120d 等长窗因子的输出
 * 会被预热截断吃掉（TSP 以 {@code FACTOR_WARMUP_DAYS} 自然日近似同题）。检验
 * 端点以<b>数据起点 → end 全分区</b>装载（工单「全量窗」），指标在完整前缀上
 * 计算——预热语义 = 前 N 日不出值、不补零，由 DSL/物化器的窗口纪律保证。
 * 工单「9+1 基础列」按需加载由列构造面等价覆盖：本仓 bar 构造（三族指标
 * 计算器 zip）一次产出全部 47 可用列，超集无额外 IO。
 *
 * <p>装载惯例与 {@link ScreenerMarketView#barsOf} 同一条 golden 构造路径
 * （adjusted 视图 → 停牌剔除 → 三族计算器 zip），不另造第二套特征计算。
 *
 * <p><b>资产面路由（checkpoint §三十九）</b>：asset_type=etf → kline_etf_enriched
 * 分表（此前 etf 请求静默用个股面板——校验在而路由缺的静默错数据，§三十三
 * 「静默错比炸更险」教训同类）；stock 缺省现行为不变。
 */
@Component
public class FactorPanelLoader {

    private static final Logger log = LoggerFactory.getLogger(FactorPanelLoader.class);

    /**
     * 全市场装载分区帽（内存护栏）：最大因子预热 240（position_240d /
     * distance_to_high_240d 的 ts_max/ts_min 窗）+ 检验区间上限 120 + 60 缓冲
     * ≈ 420 个最近交易日分区——symbols 为空（全市场）时装载到此为止，更早分区
     * 对预热窗内因子无增益却线性吃内存。显式 symbols 列表不受此帽限制
     * （FACTOR_MAX_SYMBOLS=1000 照旧）。
     */
    public static final int FULL_MARKET_MAX_PARTITIONS = 240 + 120 + 60;

    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetEnrichedRepository etfEnrichedRepository;

    public FactorPanelLoader(ParquetEnrichedRepository enrichedRepository,
                             @org.springframework.beans.factory.annotation.Qualifier("parquetEtfEnrichedRepository")
                             ParquetEnrichedRepository etfEnrichedRepository) {
        this.enrichedRepository = enrichedRepository;
        this.etfEnrichedRepository = etfEnrichedRepository;
    }

    /** 求值资产面 → enriched 仓储（上游 enriched_dirname(asset_type) 同映射）。 */
    private ParquetEnrichedRepository repoOf(String assetType) {
        return "etf".equals(assetType) ? etfEnrichedRepository : enrichedRepository;
    }

    /**
     * 装载 [数据起点, asOf] 全历史窗（symbol 升序；只含窗口内出现过行情的标的；
     * 缺省个股面）。
     *
     * @param symbols 候选标的（空/null = 全市场——分区数以
     *                {@link #FULL_MARKET_MAX_PARTITIONS} 为帽）；不含窗口行情的
     *                标的不出现在结果
     */
    public FactorMatrix loadFullHistory(Set<String> symbols, LocalDate asOf) {
        return loadFullHistory(symbols, asOf, "stock");
    }

    /** 同上（asset_type 路由求值资产面，checkpoint §三十九）。 */
    public FactorMatrix loadFullHistory(Set<String> symbols, LocalDate asOf, String assetType) {
        ParquetEnrichedRepository repo = repoOf(assetType);
        boolean selectSymbols = symbols != null && !symbols.isEmpty();
        Map<String, Map<LocalDate, EnrichedRow>> grid = new HashMap<>();
        if (selectSymbols) {
            for (String symbol : symbols) {
                grid.put(symbol, new TreeMap<>());
            }
        }
        List<LocalDate> partitions = new ArrayList<>(repo.partitionDatesDesc());
        partitions.sort(LocalDate::compareTo);
        if (!selectSymbols && partitions.size() > FULL_MARKET_MAX_PARTITIONS) {
            partitions = partitions.subList(partitions.size() - FULL_MARKET_MAX_PARTITIONS,
                    partitions.size());   // 最近 N 个交易日分区（全市场内存护栏）
        }
        int scanned = 0;
        for (LocalDate date : partitions) {
            if (date.isAfter(asOf)) {
                continue;
            }
            scanned++;
            for (EnrichedRow row : repo.readPartitionAll(date)) {
                Map<LocalDate, EnrichedRow> days = selectSymbols
                        ? grid.get(row.symbol())
                        : grid.computeIfAbsent(row.symbol(), k -> new TreeMap<>());
                if (days != null) {
                    days.put(row.date(), row);
                }
            }
        }
        // windows 按 symbol 升序（FactorMatrix.of 行序契约：symbol 升序 + 段内 date 升序）
        Map<String, List<StrategyBar>> windows = new TreeMap<>();
        for (Map.Entry<String, Map<LocalDate, EnrichedRow>> e : grid.entrySet()) {
            List<StrategyBar> bars = ScreenerMarketView.barsOf(e.getValue());
            if (!bars.isEmpty()) {
                windows.put(e.getKey(), bars);
            }
        }
        FactorMatrix matrix = FactorPanelBuilder.build(windows);
        log.info("factor panel loaded: face={}, symbols={}, rows={}, partitions={}",
                assetType, windows.size(), matrix.rowCount(), scanned);
        return matrix;
    }

    /** enriched 交易日轴（≤ asOf 升序——检验共享次期收益的全局交易日入参）。 */
    public List<LocalDate> tradingDatesUpTo(LocalDate asOf) {
        return tradingDatesUpTo(asOf, "stock");
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public List<LocalDate> tradingDatesUpTo(LocalDate asOf, String assetType) {
        List<LocalDate> out = new ArrayList<>();
        for (LocalDate date : repoOf(assetType).partitionDatesDesc()) {
            if (!date.isAfter(asOf)) {
                out.add(date);
            }
        }
        out.sort(LocalDate::compareTo);
        return out;
    }

    /** enriched 最新交易日（无落盘 → 空）。 */
    public LocalDate latestDate() {
        return latestDate("stock");
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public LocalDate latestDate(String assetType) {
        return repoOf(assetType).latestPartitionDate();
    }
}
