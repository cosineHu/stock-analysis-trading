package com.cosine.stock.app.backtest;

import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.domain.backtest.PanelCache;
import com.cosine.stock.domain.backtest.PriceBasis;
import com.cosine.stock.domain.backtest.StrategyBacktestService;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 回测面板装载视图（票 M4-03）：enriched Parquet 分区区间 →
 * {@link StrategyBacktestService.PanelData}（per-symbol 有效 bar 升序）。
 *
 * <p>装载惯例（与 {@link ScreenerMarketView} 同源）：
 * <ul>
 *   <li><b>分区扫描</b>：[start, end] 区间 + start 前 {@value #LOOKBACK_DAYS} 个
 *       交易日分区作指标预热（ScreenerMarketView.LOOKBACK_DAYS 同值同理由：
 *       覆盖 ma60/60 日极值/momentum_60d 窗口需求）；分区一次性读入（读侧
 *       per-symbol 接口会重复扫同一分区文件）；</li>
 *   <li><b>bar 构造</b>：复用 {@link ScreenerMarketView#barsOf} 同一条 golden
 *       构造路径（adjusted 视图 → 停牌剔除 → 三族计算器 zip）——不另造第二套
 *       特征计算；</li>
 *   <li><b>名称表</b>：本地无 instruments 名称数据面（TspInstrumentCatalog 亦以
 *       symbol 兜底）→ 名称缺失记空串，ST 风险警示判定退化为非 ST（adapted，
 *       与 screener 路径 null name 同口径）；</li>
 *   <li><b>预热段排除</b>：装载含预热 bar（指标窗口需要），模拟域由编排请求
 *       {@code range}（TSP formal_range 参数位）在信号评估后排除——本类只管装载。</li>
 * </ul>
 *
 * <p><b>PanelCache 包裹</b>（票 03 验收项）：LRU + TTL + single-flight——同参数
 * （symbols+start+end+资产面摘要）并发请求合并为一次构建（TSP engine.py PanelCache
 * 原始语义）；默认档容量 4、TTL 180s（TSP 同量级，容量放宽到并发回测页签数）。
 *
 * <p><b>资产面路由（checkpoint §三十八）</b>：asset_type=etf → kline_etf_enriched
 * 分表（上游 ScreenerService/ScreenerBacktest asset_type 路由同语义；请求显式
 * asset_type 传参，非目录推断——回测面参数即权威）；stock 现行为不变；缓存键含
 * 资产面（同区间双面不串缓存）。
 */
@Component
public class BacktestMarketView {

    private static final Logger log = LoggerFactory.getLogger(BacktestMarketView.class);

    /** 指标预热回看交易日分区数（ScreenerMarketView.LOOKBACK_DAYS 同源）。 */
    public static final int LOOKBACK_DAYS = ScreenerMarketView.LOOKBACK_DAYS;

    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetEnrichedRepository etfEnrichedRepository;
    private final BackwardAdjustmentFactors backwardFactors;
    private final PanelCache<StrategyBacktestService.PanelData> cache;

    /** 生产构造（双构造需显式指认注入点）。 */
    @Autowired
    public BacktestMarketView(ParquetEnrichedRepository enrichedRepository,
                              @org.springframework.beans.factory.annotation.Qualifier("parquetEtfEnrichedRepository")
                              ParquetEnrichedRepository etfEnrichedRepository,
                              BackwardAdjustmentFactors backwardFactors) {
        this(enrichedRepository, etfEnrichedRepository, backwardFactors,
                new PanelCache<>(4, 180_000L));
    }

    /** 测试注厂（注入小 TTL/容量或受控时钟）。 */
    BacktestMarketView(ParquetEnrichedRepository enrichedRepository,
                       ParquetEnrichedRepository etfEnrichedRepository,
                       BackwardAdjustmentFactors backwardFactors,
                       PanelCache<StrategyBacktestService.PanelData> cache) {
        this.enrichedRepository = enrichedRepository;
        this.etfEnrichedRepository = etfEnrichedRepository;
        this.backwardFactors = backwardFactors;
        this.cache = cache;
    }

    /** 求值资产面 → enriched 仓储（上游 enriched_dirname(asset_type) 同映射）。 */
    private ParquetEnrichedRepository repoOf(String assetType) {
        return "etf".equals(assetType) ? etfEnrichedRepository : enrichedRepository;
    }
    /**
     * 装载 [start, end]（双端闭区间）+ 指标预热的 PanelData；symbols 空表 =
     * 区间内 enriched 全量标的。结果经 PanelCache 缓存/合并。
     */
    public StrategyBacktestService.PanelData load(List<String> symbols, LocalDate start,
                                                  LocalDate end) {
        return load(symbols, start, end, "stock", PriceBasis.QFQ);
    }

    /** 同上（asset_type 路由求值资产面，checkpoint §三十八；缓存键含面）。 */
    public StrategyBacktestService.PanelData load(List<String> symbols, LocalDate start,
                                                  LocalDate end, String assetType) {
        return load(symbols, start, end, assetType, PriceBasis.QFQ);
    }

    /**
     * 同上并指定价格口径（M150）：{@link PriceBasis#HFQ} 时面板 qfq 四价 × 标的
     * {@code total}，并附逐日 {@code cum_t} 供整手/成交价回交易所口径（上游
     * {@code load_panel_for_backtest} 的 {@code BackwardAdjustment.panel} 同位——
     * 指标在缩放后的行上计算，不存在「价缩了指标没缩」的半缩放态）。
     */
    public StrategyBacktestService.PanelData load(List<String> symbols, LocalDate start,
                                                  LocalDate end, String assetType,
                                                  PriceBasis priceBasis) {
        return cache.getOrCompute(cacheKey(symbols, start, end, assetType, priceBasis),
                () -> doLoad(symbols, start, end, assetType, priceBasis));
    }

    /** 区间前缀缓存身份（#517 对偶）：数据世代 = 「截至 end 的分区面」快照身份。 */
    private String dataGeneration(LocalDate end, String assetType) {
        List<LocalDate> partitions = repoOf(assetType).partitionDatesDesc();
        long throughCount = partitions.stream().filter(d -> !d.isAfter(end)).count();
        LocalDate throughLatest = partitions.stream()
                .filter(d -> !d.isAfter(end)).findFirst().orElse(null);
        return (throughLatest == null ? "empty" : throughLatest.toString()) + "#" + throughCount;
    }

    /** 面板缓存遥测（/api/backtest/status 消费）。 */
    public PanelCache.Stats cacheStats() {
        return cache.stats();
    }

    /** enriched 最新交易日（end 缺省退让链第一环；无落盘 → null）。 */
    public LocalDate latestDate() {
        return latestDate("stock");
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public LocalDate latestDate(String assetType) {
        return repoOf(assetType).latestPartitionDate();
    }

    private StrategyBacktestService.PanelData doLoad(List<String> symbols, LocalDate start,
                                                     LocalDate end, String assetType,
                                                     PriceBasis priceBasis) {
        ParquetEnrichedRepository repo = repoOf(assetType);
        // 分区升序（旧→新）；区间内分区 + start 前预热分区
        List<LocalDate> partitions = new ArrayList<>(repo.partitionDatesDesc());
        partitions.sort(LocalDate::compareTo);
        List<LocalDate> inRange = partitions.stream().filter(d -> !d.isAfter(end)).toList();
        int firstFormal = 0;
        while (firstFormal < inRange.size() && inRange.get(firstFormal).isBefore(start)) {
            firstFormal++;
        }
        int from = Math.max(0, firstFormal - LOOKBACK_DAYS);
        List<LocalDate> scan = inRange.subList(from, inRange.size());

        boolean selectSymbols = symbols != null && !symbols.isEmpty();
        Map<String, Map<LocalDate, EnrichedRow>> grid = new HashMap<>();
        if (selectSymbols) {
            for (String symbol : symbols) {
                grid.put(symbol, new TreeMap<>());
            }
        }
        for (LocalDate date : scan) {
            for (EnrichedRow row : repo.readPartitionAll(date)) {
                Map<LocalDate, EnrichedRow> days = selectSymbols
                        ? grid.get(row.symbol())
                        : grid.computeIfAbsent(row.symbol(), k -> new TreeMap<>());
                if (days != null) {
                    days.put(row.date(), row);
                }
            }
        }

        boolean hfq = priceBasis == PriceBasis.HFQ;
        BackwardAdjustmentFactors.Snapshot factors = hfq ? backwardFactors.load(assetType) : null;
        Map<String, Map<LocalDate, Double>> scales = new LinkedHashMap<>();
        Map<String, List<StrategyBar>> barsBySymbol = new LinkedHashMap<>();
        for (Map.Entry<String, Map<LocalDate, EnrichedRow>> e : grid.entrySet()) {
            Map<LocalDate, EnrichedRow> days = e.getValue();
            if (hfq) {
                days = scaleBackward(days, factors.total(e.getKey()));
                Map<LocalDate, Double> byDate = new LinkedHashMap<>();
                for (LocalDate date : days.keySet()) {
                    byDate.put(date, factors.scale(e.getKey(), date));
                }
                scales.put(e.getKey(), byDate);
            }
            List<StrategyBar> bars = ScreenerMarketView.barsOf(days);
            if (!bars.isEmpty()) {
                barsBySymbol.put(e.getKey(), bars);
            }
        }
        log.info("backtest panel loaded: symbols={}, bars={}, partitions={}, basis={}",
                barsBySymbol.size(),
                barsBySymbol.values().stream().mapToInt(List::size).sum(),
                scan.size(), priceBasis.wire());
        // 名称表：无 instruments 名称数据面 → 空表（PanelData 记空串，非 ST 判定）
        return new StrategyBacktestService.PanelData(barsBySymbol, Map.of(), priceBasis, scales);
    }

    /**
     * 后复权投影（M150，上游 {@code BackwardAdjustment.panel} 的 PRICE_COLS 同集）：
     * 只缩放 qfq 四价；{@code rawClose/rawHigh/rawLow} 保持原始（交易所口径的既有
     * 消费面不变），量额/换手/连板不动。总因子为 1（无除权事件）时整段零拷贝。
     */
    private static Map<LocalDate, EnrichedRow> scaleBackward(Map<LocalDate, EnrichedRow> days,
                                                             double total) {
        if (total == 1.0 || days.isEmpty()) {
            return days;
        }
        Map<LocalDate, EnrichedRow> out = new TreeMap<>();
        for (Map.Entry<LocalDate, EnrichedRow> entry : days.entrySet()) {
            EnrichedRow row = entry.getValue();
            out.put(entry.getKey(), row.withPrices(row.open() * total, row.high() * total,
                    row.low() * total, row.close() * total));
        }
        return out;
    }

    /**
     * 缓存键 = symbols+区间+预热窗+<b>数据世代</b>摘要（md5 前 16 位足防碰撞，键短好排障）。
     * 世代入键（TSP #517 区间前缀缓存身份对偶）：数据面刷新（新分区落盘）即换键，
     * 陈旧面板不再靠 TTL 过期——新鲜构建即时生效（上游以「世代重试 2 次」达成，
     * 本仓以键含世代结构性规避同问题，登记实现偏差）。价格口径入键（M150：同区间
     * qfq/hfq 是两份面板）。
     */
    private String cacheKey(List<String> symbols, LocalDate start, LocalDate end,
                            String assetType, PriceBasis priceBasis) {
        List<String> normalized = symbols == null ? List.of() : symbols;
        String raw = "bt|" + assetType + "|" + priceBasis.wire() + "|" + start + "|" + end
                + "|" + LOOKBACK_DAYS + "|"
                + dataGeneration(end, assetType) + "|"
                + String.join(",", normalized);
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] bytes = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", bytes[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }
}
