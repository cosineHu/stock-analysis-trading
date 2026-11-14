package com.cosine.stock.app.kline.executor;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicatorCalculator;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicators;
import com.cosine.stock.domain.indicator.TrendBasicIndicatorCalculator;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 日K查询（票10 起源；票 M2-04 扩展指标列输出）：按 thscode 读本地 Parquet，
 * 最近 N 交易日或日期区间，每行附趋势/基础族 + 振荡/波动族指标
 * （api-contract §2.3 KlineRow 形状；指标列可空，缺失由 web 层省略）。
 *
 * <p><b>路径（票 M2-04，TSP 同款）</b>：请求窗口（最新 days 个分区或
 * [start,end] 交集）在 kline_daily_enriched 分区覆盖<b>完整</b>时，优先读
 * enriched 行——其 OHLC 已是前复权价（写入侧 {@link EnrichedUpdateExe} 保证
 * 停牌过滤 + 前复权），直接送双族计算器出指标，无需再复权；覆盖不全则整窗
 * <b>回退即时计算</b>：raw kline_daily → {@link HaltDayFilter} →
 * {@link ForwardAdjustmentCalculator}（adj_factor 仓储，无因子则原样）→
 * 双族计算器。两条路径对同一输入逐位等价（EnrichedUpdateExe 即同一组合的落盘，
 * KlineDailyQryExeTest 锁定）。窗口行 OHLC 一律输出<b>前复权价</b>（TSP kline
 * 端点语义；无因子时等于原始价）。不混用两源：一窗一路径。
 *
 * <p><b>预热回看</b>：指标窗口需请求窗口之前的行（ma60 缺 59 行预热、
 * MACD/RSI/KDJ EMA-Wilder 递推收敛；TSP 全历史计算）。端点取窗口前
 * {@link #INDICATOR_LOOKBACK_DAYS} 个交易日分区为回看段（封顶于本地可用历史），
 * 输出仍只含请求窗口——120 分区 ≈ 半年，递推标量收敛后窗口值与全历史口径的
 * 差异已低于展示精度；这是对 TSP 全历史口径的工程截断，落盘侧
 * （EnrichedUpdateExe）仍是全历史无截断。
 *
 * <p>行序按 date 升序；行内 OHLC 为前复权、raw 不出端点（契约无此列）。
 *
 * <p><b>资产三路路由（checkpoint §三十六）</b>：{@link AssetTypeResolver} 目录
 * 判定 → stock / etf / index。etf 与 stock 同构双路径（kline_etf_daily ∪
 * kline_etf_enriched，因子取 adj_factor_etf——§三十五 enriched 面直读，除权
 * 缺口不再出现在图表）；index 委托 {@link IndexDailyQryExe}（读时现算路径复用，
 * 行形状同构映射——不另造第二套指标计算）。目录缺档 → stock 缺省 = 查询落空
 * 诚实缺目录语义（不误路由）。
 */
@Component
public class KlineDailyQryExe {

    /**
     * 指标预热回看分区数：≥ ma60 预热 59 行 + BOLL 20 + KDJ 9 的窗口需求，
     * EMA/Wilder 递推随行数指数收敛（120 分区≈半年）。仅端点查询路径使用；
     * 封顶于本地可用历史（不足即全历史，头部窗口列按口径出 null）。
     */
    public static final int INDICATOR_LOOKBACK_DAYS = 120;

    private final ParquetKlineRepository klineRepository;
    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetAdjFactorRepository adjFactorRepository;
    private final ParquetKlineRepository etfKline;
    private final ParquetEnrichedRepository etfEnriched;
    private final ParquetAdjFactorRepository etfAdjFactor;
    private final AssetTypeResolver assetTypeResolver;
    private final IndexDailyQryExe indexDailyQryExe;

    /** 求值资产面仓储三件套（stock/etf 同构，路由后共用同一计算路径）。 */
    private record Face(ParquetKlineRepository kline, ParquetEnrichedRepository enriched,
                        ParquetAdjFactorRepository adjFactor) {
    }

    public KlineDailyQryExe(ParquetKlineRepository klineRepository,
                            ParquetEnrichedRepository enrichedRepository,
                            ParquetAdjFactorRepository adjFactorRepository,
                            @org.springframework.beans.factory.annotation.Qualifier("parquetEtfKlineRepository")
                            ParquetKlineRepository etfKline,
                            @org.springframework.beans.factory.annotation.Qualifier("parquetEtfEnrichedRepository")
                            ParquetEnrichedRepository etfEnriched,
                            @org.springframework.beans.factory.annotation.Qualifier("parquetEtfAdjFactorRepository")
                            ParquetAdjFactorRepository etfAdjFactor,
                            AssetTypeResolver assetTypeResolver,
                            IndexDailyQryExe indexDailyQryExe) {
        this.klineRepository = klineRepository;
        this.enrichedRepository = enrichedRepository;
        this.adjFactorRepository = adjFactorRepository;
        this.etfKline = etfKline;
        this.etfEnriched = etfEnriched;
        this.etfAdjFactor = etfAdjFactor;
        this.assetTypeResolver = assetTypeResolver;
        this.indexDailyQryExe = indexDailyQryExe;
    }

    public Result query(String symbol, int days) {
        return query(symbol, null, null, days);
    }

    public Result query(String symbol, LocalDate start, LocalDate end) {
        return query(symbol, start, end, Integer.MAX_VALUE);
    }

    /**
     * 资产三路路由（checkpoint §三十六，上游 get_daily resolve_asset_type 分流
     * 同语义）：stock → 个股面（现行为不变）；etf → kline_etf_daily/enriched
     * 同构双路径（enriched 覆盖时优先——已前复权；回退 raw + adj_factor_etf 现算）；
     * index → 委托 {@link IndexDailyQryExe}（复用其读时现算路径，行形状同构映射
     * ——不另造第二套指标计算）。
     */
    private Result query(String symbol, LocalDate start, LocalDate end, int days) {
        String thscode = Thscode.normalize(symbol);
        String assetType = assetTypeResolver.resolve(thscode);
        if (AssetTypeResolver.INDEX.equals(assetType)) {
            IndexDailyQryExe.Result ir = start != null
                    ? indexDailyQryExe.query(thscode, start, end)
                    : indexDailyQryExe.query(thscode, days);
            List<Row> rows = ir.rows().stream()
                    .map(r -> new Row(r.kline(), r.trend(), r.oscillator()))
                    .toList();
            return new Result(thscode, rows);
        }
        Face face = AssetTypeResolver.ETF.equals(assetType)
                ? new Face(etfKline, etfEnriched, etfAdjFactor)
                : new Face(klineRepository, enrichedRepository, adjFactorRepository);
        List<LocalDate> allDates = unionDatesDesc(face);
        List<LocalDate> window = windowDatesDesc(allDates, start, end, days);
        if (window.isEmpty()) {
            return new Result(thscode, List.of());
        }
        LocalDate windowEnd = window.get(0);
        LocalDate windowStart = window.get(window.size() - 1);
        // 回看段起点：窗口最旧分区再往前的 LOOKBACK 个分区（封顶于最早分区）
        int windowStartIdx = allDates.indexOf(windowStart);
        LocalDate lookbackStart = allDates.get(Math.min(
                windowStartIdx + INDICATOR_LOOKBACK_DAYS, allDates.size() - 1));

        List<Row> rows = enrichedCovers(face, window)
                ? rowsFromEnriched(face, thscode, lookbackStart, windowEnd, windowStart)
                : rowsFromRaw(face, thscode, lookbackStart, windowEnd, windowStart);
        return new Result(thscode, rows);
    }

    /** enriched 覆盖判定：窗口内每个分区都有 enriched 分区 → 优先路径。 */
    private boolean enrichedCovers(Face face, List<LocalDate> windowDatesDesc) {
        return new LinkedHashSet<>(face.enriched().partitionDatesDesc())
                .containsAll(windowDatesDesc);
    }

    /** 优先路径：enriched 行（已前复权、已停牌过滤）直接算指标。 */
    private List<Row> rowsFromEnriched(Face face, String thscode, LocalDate lookbackStart,
                                       LocalDate windowEnd, LocalDate windowStart) {
        List<KlineRow> input = new ArrayList<>();
        for (EnrichedRow row : face.enriched().readDaily(thscode, lookbackStart, windowEnd)) {
            input.add(row.adjusted());
        }
        return computeRows(HaltDayFilter.filter(input), List.of(), windowStart);
    }

    /** 回退路径：raw → 停牌过滤 → 前复权（无因子原样）→ 算指标。 */
    private List<Row> rowsFromRaw(Face face, String thscode, LocalDate lookbackStart,
                                  LocalDate windowEnd, LocalDate windowStart) {
        List<KlineRow> input = HaltDayFilter.filter(
                face.kline().readDaily(thscode, lookbackStart, windowEnd));
        return computeRows(input, face.adjFactor().read(thscode), windowStart);
    }

    /**
     * 双族指标计算 + 窗口截取：input 为停牌过滤后的升序行；factors 非空时先
     * 前复权（enriched 路径传空——已复权，禁止二次复权）。输出仅窗口内行。
     */
    private List<Row> computeRows(List<KlineRow> input, List<AdjustmentFactor> factors,
                                  LocalDate windowStart) {
        if (input.isEmpty()) {
            return List.of();
        }
        List<KlineRow> adjusted = factors.isEmpty()
                ? input
                : ForwardAdjustmentCalculator.forwardAdjust(input, factors);
        List<TrendBasicIndicators> trend = TrendBasicIndicatorCalculator.compute(adjusted);
        List<OscillatorVolatilityIndicators> oscillator =
                OscillatorVolatilityIndicatorCalculator.compute(adjusted);

        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < adjusted.size(); i++) {
            KlineRow row = adjusted.get(i);
            if (row.date().isBefore(windowStart)) {
                continue;   // 回看段仅作预热，不出窗
            }
            rows.add(new Row(row, trend.get(i), oscillator.get(i)));
        }
        return rows;
    }

    /** raw ∪ enriched 分区日期（新在前）——窗口视野 = 最新已知交易日。 */
    private List<LocalDate> unionDatesDesc(Face face) {
        LinkedHashSet<LocalDate> union = new LinkedHashSet<>();
        union.addAll(face.kline().partitionDatesDesc());
        union.addAll(face.enriched().partitionDatesDesc());
        List<LocalDate> dates = new ArrayList<>(union);
        dates.sort(LocalDate::compareTo);
        Collections.reverse(dates);
        return dates;
    }

    /** 请求窗口（新在前）：days 模式取最新 N 个分区；区间模式取 [start,end] 交集。 */
    private List<LocalDate> windowDatesDesc(List<LocalDate> allDates,
                                            LocalDate start, LocalDate end, int days) {
        if (start == null) {
            return allDates.subList(0, Math.min(Math.max(days, 0), allDates.size()));
        }
        List<LocalDate> window = new ArrayList<>();
        for (LocalDate date : allDates) {
            if (!date.isBefore(start) && !date.isAfter(end)) {
                window.add(date);
            }
        }
        return window;
    }

    /** 单行视图：前复权行情 + 双族指标（web 层逐列展开，null 省略）。 */
    public record Row(KlineRow kline, TrendBasicIndicators trend,
                      OscillatorVolatilityIndicators oscillator) {
    }

    public record Result(String symbol, List<Row> rows) {
    }
}
