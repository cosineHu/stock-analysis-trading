package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.PriceLimits;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 市场级派生指标计算器（票 M2-05；INTEGRATION-PLAN §10.1 四件，纯 domain 无 Spring）。
 *
 * <p><b>口径为本项目原创</b>——TSP 无市场聚合层，非移植、无 golden 对拍、无
 * port-trace 义务；公式边界由 MarketIndicatorsCalculatorTest 锁定。计算底座 =
 * enriched 快照聚合（§10.1：与个股指标同构）：当日全标的快照 + 截至前日的回看
 * 窗口行（调用方供数，惯例 60 分区；计算域 = enriched 分区内全部标的）。
 *
 * <p>四件公式（changePct = 今日收盘 / 最近可得前收 − 1；前收 = 回看窗口内该标的
 * 最后一根收盘——停牌缺口取停牌前收盘；无历史行 → changePct null）：
 * <pre>
 * 市场宽度 breadth（右侧占比族）：
 *   aboveMaN  = close &gt; maN（ma 经 {@link TrendBasicIndicatorCalculator}，窗口 =
 *               该标的回看历史 + 当日；行数 &lt; N → ma null → 不计入上方、仍在分母）
 *   ratioN    = aboveMaN / total（total = 当日快照标的数；仅空市场为 null）
 *   上涨参与度：advancingCount（changePct &gt; 0）/ changeKnownCount（有前收者）
 *
 * 市场集中度 concentration（头部 10 家占比，0-1）：
 *   top10PctGainShare = Σ top10(正涨幅) / Σ(全部正涨幅)     无上涨家 → null
 *   top10AmountShare  = Σ top10(成交额) / Σ(全部成交额)     无正额 → null
 *   （≤10 家上涨/有额时恒 1.0——公式性质，非缺陷）
 *
 * 市场温度计 temperature（0-100；权重和内部归一，子分缺失时其份额剔除重归一
 *   ——数据缺失不伪装成 0 分；全部子分缺失 → null）：
 *   trendBreadthScore         = aboveMa20Ratio × 100
 *   advanceParticipationScore = advancing / changeKnown × 100（无有前收者 → null）
 *   liquidityScore            = min(今日总成交额 / 最近 20 个有额交易日均额, 2) × 50
 *                               （今日全缺额或无基线 → null）
 *   speculationScore          = min(涨停家数×5 + 近涨停家数, 100)
 *                               涨停 = enriched consecutive_limit_ups ≥ 1；
 *                               近涨停 = 未触板且 板块限价×0.9 ≤ changePct &lt; 板块限价
 *                               （{@link PriceLimits#boardLimitPct}；M2 无名称表，
 *                               主板 ST 5% 历史口径不参与——已知近似）
 *
 * 活跃市值指数 activeMarketIndex（§10.1「活跃成交市值口径」的 MVP 近似：本地无
 *   流通股本表，以<b>成交额加权</b>代替流通市值加权——即成交额加权指数；接入股本
 *   数据后升级为真·活跃市值口径）：
 *   index  = baseline × Σᵢ (amountᵢ/A) × (1 + changePctᵢ)
 *            （A = Σ amountᵢ；i 限于 amount&gt;0 且有前收者；无贡献者 → 基线原样）
 *   baseline = prevActiveIndex（非正视同缺失）否则 1000 基点；调用方读上一交易日
 *              快照传入实现跨日续算
 * </pre>
 *
 * <p>边界契约：今日快照空 → {@link MarketIndicators#empty()}（total=0、其余 null，
 * 调用方跳过落盘）；今日行必须同一交易日（违者 IllegalArgumentException）；
 * 回看窗口混入当日及以后行将被防御性剔除。
 */
public final class MarketIndicatorsCalculator {

    /** 集中度头部 N（top10 涨幅/成交额占比）。 */
    static final int TOP_N = 10;
    /** 近涨停判定系数：涨幅 ∈ [板块限价×0.9, 板块限价)。 */
    static final double NEAR_LIMIT_FACTOR = 0.9;
    /** 每家涨停对投机分的贡献（分）。 */
    static final double SPECULATION_PER_LIMIT_UP = 5.0;
    /** 投机分封顶。 */
    static final double SPECULATION_CAP = 100.0;
    /** 流动性分：额比（今日/基线）封顶，=2 即满分。 */
    static final double LIQUIDITY_RATIO_CAP = 2.0;
    /** 流动性基线窗口：最近 20 个有额交易日。 */
    static final int LIQUIDITY_TRAILING_DAYS = 20;
    /** 活跃指数基点（无前值时）。 */
    static final double ACTIVE_INDEX_BASE = 1000.0;

    private MarketIndicatorsCalculator() {
    }

    /**
     * 计算单日市场级指标。
     *
     * @param todayRows      当日全标的 enriched 快照（同一交易日；前复权价）
     * @param historyRows    截至前日的回看窗口行（惯例 60 分区；乱序可，防御剔除当日及以后）
     * @param prevActiveIndex 上一交易日活跃指数（跨日续算；null/非正 → 1000 基点）
     * @param weights        温度计权重（内部归一；子分缺失重归一）
     */
    public static MarketIndicators compute(List<EnrichedRow> todayRows,
                                           List<EnrichedRow> historyRows,
                                           Double prevActiveIndex,
                                           TemperatureWeights weights) {
        if (todayRows == null || todayRows.isEmpty()) {
            return MarketIndicators.empty();
        }
        LocalDate today = todayRows.get(0).date();
        for (EnrichedRow row : todayRows) {
            if (!row.date().equals(today)) {
                throw new IllegalArgumentException("today rows must share one trade date: "
                        + row.symbol() + " " + row.date() + " vs " + today);
            }
        }

        // 回看窗口按 symbol 分组、组内按 date 升序（防御剔除当日及以后行）
        Map<String, List<EnrichedRow>> historyBySymbol = new LinkedHashMap<>();
        if (historyRows != null) {
            for (EnrichedRow row : historyRows) {
                if (!row.date().isBefore(today)) {
                    continue;
                }
                historyBySymbol.computeIfAbsent(row.symbol(), s -> new ArrayList<>()).add(row);
            }
        }
        for (List<EnrichedRow> rows : historyBySymbol.values()) {
            rows.sort(Comparator.comparing(EnrichedRow::date));
        }

        int aboveMa5 = 0;
        int aboveMa20 = 0;
        int aboveMa60 = 0;
        int advancing = 0;
        int changeKnown = 0;
        int limitUps = 0;
        int nearLimitUps = 0;
        List<Double> gains = new ArrayList<>();
        List<Double> amounts = new ArrayList<>();
        double todayAmountTotal = 0;
        boolean hasTodayAmount = false;
        double grossAmount = 0;
        double weightedGross = 0;

        for (EnrichedRow row : todayRows) {
            List<EnrichedRow> symbolHistory =
                    historyBySymbol.getOrDefault(row.symbol(), List.of());

            // 宽度：该标的（历史 + 当日）序列上跑趋势族，取当日行的 ma5/20/60
            List<KlineRow> series = new ArrayList<>(symbolHistory.size() + 1);
            for (EnrichedRow h : symbolHistory) {
                series.add(h.adjusted());
            }
            series.add(row.adjusted());
            TrendBasicIndicators ti = TrendBasicIndicatorCalculator.compute(series)
                    .get(series.size() - 1);
            if (ti.ma5() != null && row.close() > ti.ma5()) {
                aboveMa5++;
            }
            if (ti.ma20() != null && row.close() > ti.ma20()) {
                aboveMa20++;
            }
            if (ti.ma60() != null && row.close() > ti.ma60()) {
                aboveMa60++;
            }

            // 涨跌：前收 = 窗口内最后一根收盘（缺口取停牌前收盘）
            Double changePct = null;
            if (!symbolHistory.isEmpty()) {
                double prevClose = symbolHistory.get(symbolHistory.size() - 1).close();
                if (prevClose > 0) {
                    changePct = row.close() / prevClose - 1;
                }
            }
            if (changePct != null) {
                changeKnown++;
                if (changePct > 0) {
                    advancing++;
                    gains.add(changePct);
                }
            }

            // 成交额族
            Double amount = row.amount();
            if (amount != null && amount > 0) {
                amounts.add(amount);
                todayAmountTotal += amount;
                hasTodayAmount = true;
            }

            // 投机活跃度：涨停（enriched 连板计数）与近涨停（0.9×板块限价 ≤ 涨幅 < 限价）
            if (row.consecutiveLimitUps() >= 1) {
                limitUps++;
            } else if (changePct != null) {
                double limit = PriceLimits.boardLimitPct(row.symbol());
                if (changePct >= NEAR_LIMIT_FACTOR * limit && changePct < limit) {
                    nearLimitUps++;
                }
            }

            // 活跃指数贡献（amount 加权毛收益）
            if (amount != null && amount > 0 && changePct != null) {
                grossAmount += amount;
                weightedGross += amount * (1 + changePct);
            }
        }

        int total = todayRows.size();
        MarketIndicators.Breadth breadth = new MarketIndicators.Breadth(
                total, aboveMa5, aboveMa20, aboveMa60,
                aboveMa5 / (double) total, aboveMa20 / (double) total, aboveMa60 / (double) total,
                advancing, changeKnown);
        MarketIndicators.Concentration concentration = new MarketIndicators.Concentration(
                topShare(gains), topShare(amounts));

        Double trailingAvg = trailingAmountAverage(historyBySymbol.values());
        Double trendScore = breadth.aboveMa20Ratio() * 100;
        Double participationScore = changeKnown == 0 ? null : advancing * 100.0 / changeKnown;
        Double liquidityScore = hasTodayAmount && trailingAvg != null && trailingAvg > 0
                ? Math.min(todayAmountTotal / trailingAvg, LIQUIDITY_RATIO_CAP)
                        / LIQUIDITY_RATIO_CAP * 100
                : null;
        Double speculationScore = Math.min(
                limitUps * SPECULATION_PER_LIMIT_UP + nearLimitUps, SPECULATION_CAP);
        MarketIndicators.Temperature temperature = new MarketIndicators.Temperature(
                trendScore, participationScore, liquidityScore, speculationScore,
                weightedScore(weights, trendScore, participationScore, liquidityScore,
                        speculationScore));

        double baseline = prevActiveIndex != null && prevActiveIndex > 0
                ? prevActiveIndex : ACTIVE_INDEX_BASE;
        Double activeMarketIndex =
                grossAmount > 0 ? baseline * weightedGross / grossAmount : baseline;

        return new MarketIndicators(breadth, concentration, temperature, activeMarketIndex);
    }

    /** 头部 N 占比：Σ top10 / Σ 全量；空列表或全量 ≤ 0 → null。 */
    static Double topShare(List<Double> values) {
        if (values.isEmpty()) {
            return null;
        }
        double total = 0;
        for (Double v : values) {
            total += v;
        }
        if (total <= 0) {
            return null;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.reverseOrder());
        double top = 0;
        for (int i = 0; i < Math.min(TOP_N, sorted.size()); i++) {
            top += sorted.get(i);
        }
        return top / total;
    }

    /** 流动性基线：按日聚合全市场额后取最近 20 个有额日均値；无任何额数据 → null。 */
    static Double trailingAmountAverage(Iterable<List<EnrichedRow>> historyBySymbol) {
        TreeMap<LocalDate, Double> perDate = new TreeMap<>();
        for (List<EnrichedRow> rows : historyBySymbol) {
            for (EnrichedRow row : rows) {
                if (row.amount() != null) {
                    perDate.merge(row.date(), row.amount(), Double::sum);
                }
            }
        }
        if (perDate.isEmpty()) {
            return null;
        }
        int from = Math.max(0, perDate.size() - LIQUIDITY_TRAILING_DAYS);
        double sum = 0;
        int i = 0;
        for (Double v : perDate.values()) {
            if (i++ >= from) {
                sum += v;
            }
        }
        return sum / (perDate.size() - from);
    }

    /** 温度复合分：可用子分按权重份额加权、份额重归一、[0,100] 封界；全缺 → null。 */
    static Double weightedScore(TemperatureWeights w, Double trend, Double participation,
                                Double liquidity, Double speculation) {
        double acc = 0;
        double wsum = 0;
        if (trend != null) {
            acc += w.trendBreadthShare() * trend;
            wsum += w.trendBreadthShare();
        }
        if (participation != null) {
            acc += w.advanceParticipationShare() * participation;
            wsum += w.advanceParticipationShare();
        }
        if (liquidity != null) {
            acc += w.liquidityShare() * liquidity;
            wsum += w.liquidityShare();
        }
        if (speculation != null) {
            acc += w.speculationShare() * speculation;
            wsum += w.speculationShare();
        }
        if (wsum == 0) {
            return null;
        }
        return Math.max(0, Math.min(100, acc / wsum));
    }
}
