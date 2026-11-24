package com.cosine.stock.app.screener;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 初筛 Stage-1（票 M2-07 两阶段编排第一阶段）：标的池 → 数据就绪性 → 流动性/
 * 基础条件粗过滤，产出精筛候选（规模可控）。求值资产面路由（checkpoint §三十五）：
 * asset_type=stock → kline_daily_enriched，etf → kline_etf_enriched（上游
 * ScreenerService.enriched_dirname(asset_type) 同语义；null/stock 缺省个股面）。
 *
 * <p><b>basic_filter 镜像</b>：TSP 引擎对每个策略合并
 * {@code DEFAULT_BASIC_FILTER}（策略 META.basic_filter 增量覆盖——26 个 vendored
 * builtin 中仅 trend_breakout 声明增量）后作矩阵资产级预过滤。票06 Java 侧
 * builtin 只移植了 compute_signals 条件语义（META 元数据随后续票接线），本阶段
 * 套用 DEFAULT_BASIC_FILTER 共同核心的等价 Java 判定：
 * <ul>
 *   <li>停牌剔除——{@link HaltDayFilter} 语义（open=high=0 或 volume=amount=0；
 *       null = 未披露 ≠ 0，不判停牌）；</li>
 *   <li>价格带 [3, 300]——前复权 close（TSP price_min/price_max）；</li>
 *   <li>成交额 ≥ 0.2 亿——当日 amount（TSP amount_min；null = 未披露 →
 *       条件不成立剔除，fail-closed）；</li>
 *   <li>排除 ST——name 含 "ST"（M131 起生效：instruments 名称面接入
 *       {@link #isStRisk}；名称缺失的标的不排除——缺料不臆造，宁宽勿严）；</li>
 *   <li>总市值 ≥ 10 亿（{@link ScreenerFields#MARKET_CAP_MIN}，M132 起生效：
 *       close × instruments.total_shares；维表缺股本 → 不判定，缺料不臆造）；</li>
 *   <li>排除次新——上市日距 as_of 不足 30 日历日（
 *       {@link ScreenerFields#EXCLUDE_NEW_DAYS}，M132 起生效；缺上市日 → 不判定）；</li>
 *   <li>boards 白名单——本仓五个板块判定（沪主板/深主板/创业板/科创板/北交所）
 *       已覆盖全部 A 股代码段，{@code 其他} 恒不出现，故等价于无过滤（M132 记录）。</li>
 * </ul>
 * 更严的策略级增量（如 trend_breakout 价格 5~200）在 Java 侧 META 缺位下由
 * 精筛 {@code evaluate} 的条件语义兜底；初筛定位为<b>性能门</b>，宁宽勿严
 * （过严会产生策略假阴性，宽进不损正确性）。
 *
 * <p>数据就绪性：as_of 分区缺失/为空 → 候选为空（上游降级为 0 行结果，不报错）。
 */
@Component
public class ScreenerStage1Exe {

    public static final String ASSET_STOCK = "stock";
    public static final String ASSET_ETF = "etf";

    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetEnrichedRepository etfEnrichedRepository;
    /** 名称面（ST 排除用；ETF 面无名称表 → 不排除，见 passesBasicFilter 调用点）。 */
    private final ParquetInstrumentsRepository instruments;

    public ScreenerStage1Exe(ParquetEnrichedRepository enrichedRepository,
                             @Qualifier("parquetEtfEnrichedRepository")
                             ParquetEnrichedRepository etfEnrichedRepository,
                             ParquetInstrumentsRepository instruments) {
        this.enrichedRepository = enrichedRepository;
        this.etfEnrichedRepository = etfEnrichedRepository;
        this.instruments = instruments;
    }

    /**
     * asset_type 归一（SCREENER-007 唯一门）：null/""/stock → stock，etf → etf，
     * 其余 fail-closed 400（index 面无策略目录，同样不收）。
     */
    public static String normalizeAssetType(String raw) {
        if (raw == null || raw.isBlank() || ASSET_STOCK.equals(raw)) {
            return ASSET_STOCK;
        }
        if (ASSET_ETF.equals(raw)) {
            return ASSET_ETF;
        }
        throw new BizException("SCREENER-007",
                "asset_type must be 'stock' or 'etf': " + raw);
    }

    /** 求值资产面 → enriched 仓储（上游 enriched_dirname 同映射）。 */
    private ParquetEnrichedRepository repo(String assetType) {
        return ASSET_ETF.equals(assetType) ? etfEnrichedRepository : enrichedRepository;
    }

    /**
     * 单个候选：初筛通过的 as-of 日 bar。<b>注意</b>：初筛门控只用 enriched 基础列，
     * 此 bar 的 derived 指标族为 null（{@code new StrategyBar(row, null, null, null)}）——
     * 指标/因子消费<b>必须</b>经 {@code ScreenerMarketView.loadWindows} 取全量计算窗口
     * bar，直接在 Candidate.bar() 上求派生列会静默 fail-closed 成 NaN（票 M4-05 陷阱）。
     */
    public record Candidate(String symbol, StrategyBar bar) {
    }

    /** 初筛结果：as_of（请求值或最新分区日；无任何数据 → null）+ 候选（symbol 升序）。 */
    public record Stage1Result(LocalDate asOf, List<Candidate> candidates) {

        public boolean ready() {
            return asOf != null && !candidates.isEmpty();
        }
    }

    /**
     * 执行初筛（preset 策略路径：套 DEFAULT_BASIC_FILTER 共同核心，类注释逐条）。
     * as_of 为 null 时取 enriched 最新交易日；请求日无分区/空分区 → 返回空候选
     * （不抛错）。缺省个股面。
     */
    public Stage1Result select(LocalDate asOf, Collection<String> pool) {
        return select(asOf, pool, ScreenerStage1Exe::passesBasicFilter, ASSET_STOCK);
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public Stage1Result select(LocalDate asOf, Collection<String> pool, String assetType) {
        String normalized = normalizeAssetType(assetType);
        // TSP _basic_filter_for_asset（878c3e511 / #215）：股票专属价格带 [3,300]
        // 对 ETF 不可满足（单价普遍 0.5~7 元），套用会把候选静默清零。非股票面
        // 只保留停牌 + 成交额闸门（ETF enriched 的 amount 是真实值）。
        Predicate<StrategyBar> gate = ASSET_STOCK.equals(normalized)
                ? ScreenerStage1Exe::passesBasicFilter
                : ScreenerStage1Exe::passesNonStockBasicFilter;
        return select(asOf, pool, gate, normalized);
    }

    /**
     * 初筛（/run 自定义条件路径）：TSP 的 /run 只做 pool 过滤 + 条件求值，
     * basic_filter 是 preset 策略矩阵的预筛——本路径<b>不套价格带/成交额粗滤</b>
     * （否则 close &lt; 3 之类条件恒空），只保留数据就绪性 + 停牌剔除
     * （enriched 落盘侧已保证，属冗余防御）。缺省个股面。
     */
    public Stage1Result selectRaw(LocalDate asOf, Collection<String> pool) {
        return select(asOf, pool, ScreenerStage1Exe::notHalted, ASSET_STOCK);
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public Stage1Result selectRaw(LocalDate asOf, Collection<String> pool, String assetType) {
        return select(asOf, pool, ScreenerStage1Exe::notHalted, assetType);
    }

    /** as_of 解析（请求值优先，缺省回落 enriched 最新交易日）。 */
    public LocalDate resolveAsOf(LocalDate asOf) {
        return resolveAsOf(asOf, ASSET_STOCK);
    }

    /** 同上（asset_type 路由求值资产面）。 */
    public LocalDate resolveAsOf(LocalDate asOf, String assetType) {
        return asOf != null ? asOf : repo(assetType).latestPartitionDate();
    }

    private Stage1Result select(LocalDate asOf, Collection<String> pool,
                                Predicate<StrategyBar> gate, String assetType) {
        LocalDate day = resolveAsOf(asOf, assetType);
        if (day == null) {
            return new Stage1Result(null, List.of());   // 冷启动：无任何 enriched 落盘
        }
        Set<String> wanted = pool == null || pool.isEmpty()
                ? null
                : normalizePool(pool);
        if (wanted != null && wanted.isEmpty()) {
            return new Stage1Result(day, List.of());
        }
        List<EnrichedRow> partition = repo(assetType).readPartitionAll(day);
        // M131：ST 排除需要名称面。个股面一次性取全量名称（单文件懒加载 + mtime 缓存，
        // 与 OverviewQryExe 同一路径）；ETF 面无名称表 → 空 map（不排除，宁宽勿严）。
        boolean stockFace = ASSET_STOCK.equals(assetType);
        Map<String, ParquetInstrumentsRepository.InstrumentRow> catalog =
                stockFace ? instruments.all() : Map.of();
        List<Candidate> candidates = new ArrayList<>();
        for (EnrichedRow row : partition) {
            if (wanted != null && !wanted.contains(row.symbol())) {
                continue;
            }
            ParquetInstrumentsRepository.InstrumentRow inst = catalog.get(row.symbol());
            String instName = inst == null ? null : inst.name();
            if (isStRisk(instName)) {
                continue;   // exclude_st（TSP DEFAULT_BASIC_FILTER）
            }
            if (!passesMarketCapFloor(row, inst)) {
                continue;   // market_cap_min（M132）
            }
            if (!passesListingAge(row.symbol(), day, inst)) {
                continue;   // exclude_new_days（M132）
            }
            StrategyBar bar = new StrategyBar(row, null, null, null);
            if (gate.test(bar)) {
                candidates.add(new Candidate(row.symbol(), bar));
            }
        }
        candidates.sort(Comparator.comparing(Candidate::symbol));
        return new Stage1Result(day, List.copyOf(candidates));
    }

    /** 停牌防御（HaltDayFilter 语义；enriched 落盘侧已保证，冗余设防）。 */
    static boolean notHalted(StrategyBar bar) {
        return !HaltDayFilter.isHalted(bar.enriched().adjusted());
    }

    /** DEFAULT_BASIC_FILTER 共同核心（类注释逐条镜像）。 */
    static boolean passesBasicFilter(StrategyBar bar) {
        if (!notHalted(bar)) {
            return false;   // exclude_halted（TSP filter_halt_days 同语义）
        }
        if (!passesStockPriceBand(bar)) {
            return false;
        }
        return passesAmountFloor(bar);
    }

    /**
     * 非股票面（ETF）基础闸门（TSP _basic_filter_for_asset / #215）：股票专属
     * 价格带 [3,300] 与板块/股本/换手率界对 ETF 不可满足，须中和；本仓 Java
     * 基础闸只有价格带 + 成交额 + 停牌，故这里只跳过价格带，其余保留。
     */
    static boolean passesNonStockBasicFilter(StrategyBar bar) {
        return notHalted(bar) && passesAmountFloor(bar);
    }

    /** 股票专属价格带 [3,300]（NaN 比较恒 false → 剔除）。 */
    private static boolean passesStockPriceBand(StrategyBar bar) {
        double close = bar.close();
        return close >= ScreenerFields.PRICE_MIN && close <= ScreenerFields.PRICE_MAX;
    }

    /** 成交额 ≥ 0.2 亿；null = 未披露 → 剔除（fail-closed）。 */
    private static boolean passesAmountFloor(StrategyBar bar) {
        Double amount = bar.amount();
        return amount != null && amount >= ScreenerFields.AMOUNT_MIN;
    }

    /** 名称 ST 判定（名称缺失 → 不排除：缺料不臆造，上游 name=null 同不触发）。 */
    static boolean isStRisk(String name) {
        return name != null && name.toUpperCase(Locale.ROOT).contains("ST");
    }

    /**
     * 总市值下限（M132，TSP {@code market_cap_min}）：close × total_shares。
     * 股本未披露 → **不判定**（返回 true）——初筛是性能门，缺料时宁宽勿严，
     * 与「排除 ST」同一取舍（假阴性比多算几只代价更高）。
     */
    static boolean passesMarketCapFloor(EnrichedRow row,
                                        ParquetInstrumentsRepository.InstrumentRow inst) {
        Double shares = inst == null ? null : inst.totalShares();
        if (shares == null || shares <= 0) {
            return true;
        }
        return row.close() * shares >= ScreenerFields.MARKET_CAP_MIN;
    }

    /**
     * 次新排除（M132，TSP {@code exclude_new_days}）：上市日距评估日不足 30
     * 日历日 → 排除。缺上市日 → 不判定。日历日而非交易日：上游同口径
     * （{@code (as_of - listing_date).days}），且交易日近似需要额外分区枚举。
     */
    static boolean passesListingAge(String symbol, LocalDate asOf,
                                    ParquetInstrumentsRepository.InstrumentRow inst) {
        String raw = inst == null ? null : inst.listingDate();
        if (raw == null || raw.isEmpty()) {
            return true;
        }
        LocalDate listing;
        try {
            listing = LocalDate.parse(raw.substring(0, Math.min(10, raw.length())));
        } catch (RuntimeException e) {
            return true;   // 脏值不判定（不因维表格式问题静默清空候选）
        }
        return ChronoUnit.DAYS.between(listing, asOf) >= ScreenerFields.EXCLUDE_NEW_DAYS;
    }

    /** 池归一：thscode 规范形去重（裸代码归一，非法代码剔除——不拖垮整池）。 */
    private static Set<String> normalizePool(Collection<String> pool) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : pool) {
            try {
                out.add(Thscode.normalize(raw));
            } catch (IllegalArgumentException ignored) {
                // 非法代码：不入池（不中断整次筛选）
            }
        }
        return out;
    }
}
