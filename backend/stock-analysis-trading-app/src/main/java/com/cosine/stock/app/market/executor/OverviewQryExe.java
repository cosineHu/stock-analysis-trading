package com.cosine.stock.app.market.executor;

import com.cosine.stock.app.kline.executor.EnrichedUpdateExe;
import com.cosine.stock.app.realtime.IntradayQuotePoller;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreakCalculator;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 市场总览聚合（TSP /api/overview/market 镜像，dashboard-settings-mirror 票02）。
 *
 * <p>装配语义逐条对齐上游 app/services/market_overview_builder.py（分带边界、
 * 连板 tiers、板块=代码前缀、radar 六维 _score 公式、emotion 分带），数据面映射：
 * enriched 日分区（全市场行 + 前日分区前复权收 → change_pct 小数）、
 * MarketIndicators（aboveMa5/20/60 计数）、kline 分区（核心指数最近两日）。
 *
 * <p>此前 broken/new_high/new_low/vol_ratio 族按「无信号列」口径恒出 0/1.0，
 * M129 起改为真算（数据面本就在位，只是没接线）：
 * <ul>
 *   <li>broken/seal_rate：{@code raw_high} 触涨停价而 {@code raw_close} 未收在
 *       涨停价（{@link #brokenCount}，判定价口径同 LimitStreakCalculator）；</li>
 *   <li>new_high/new_low/avg_vol_ratio/high_vol_ratio：60 日收盘极值 + 5 日量比，
 *       由 {@link MarketWindowStatsExe} 从 120 个 enriched 分区增量算出（带缓存）。</li>
 * </ul>
 * 仍无数据面的键（turnover_rate 本部署全空、concept/industry_rank 空表、
 * failed/fake_up/fake_down 上游同样恒 0）按上游口径原样保留。null=未披露不补零。
 * 本地无个股名称时 name 回落 symbol（与 TspInstrumentCatalog 占位一致）。
 */
@Component
public class OverviewQryExe {

    /** 上市初期无涨跌幅窗口的判定余量：30 日历日必然多于 5 个交易日。 */
    static final int RECENT_LISTING_MARGIN_DAYS = 30;

    /** 行 + 当日涨跌幅（小数；前日分区前复权收缺失为 null）。 */
    private record Quote(EnrichedRow row, Double changePct) {}

    private final ParquetEnrichedRepository enriched;
    private final ParquetMarketIndicatorsRepository marketIndicators;
    private final IntradayQuotePoller poller;
    private final IndexQuoteQryExe indexQuotes;
    private final ParquetInstrumentsRepository instruments;
    private final MarketWindowStatsExe windowStats;

    public OverviewQryExe(ParquetEnrichedRepository enriched,
                          ParquetMarketIndicatorsRepository marketIndicators,
                          IntradayQuotePoller poller,
                          IndexQuoteQryExe indexQuotes,
                          ParquetInstrumentsRepository instruments,
                          MarketWindowStatsExe windowStats) {
        this.enriched = enriched;
        this.marketIndicators = marketIndicators;
        this.poller = poller;
        this.indexQuotes = indexQuotes;
        this.instruments = instruments;
        this.windowStats = windowStats;
    }

    /** GET /api/overview/market（as_of 缺省=最新有数据日）。 */
    public Map<String, Object> marketOverview(LocalDate asOf) {
        LocalDate latest = resolveLatest(asOf);
        List<Map<String, Object>> indices =
                indexQuotes.quotes(List.copyOf(IndexQuoteQryExe.CORE_INDEX_NAMES.keySet()));
        if (latest == null) {
            return zeroShape(indices);
        }

        List<EnrichedRow> rows = enriched.readPartitionAll(latest);
        Map<String, Double> prevClose = prevAdjustedCloses(latest);

        // change_pct 小数（前复权收对前日分区前复权收）；上游 change_pct 同为小数口径
        List<Quote> quotes = new ArrayList<>(rows.size());
        for (EnrichedRow r : rows) {
            Double prev = prevClose.get(r.symbol());
            Double pct = prev == null || prev == 0 ? null : (r.close() / prev - 1);
            quotes.add(new Quote(r, pct));
        }
        // 过滤真停牌（volume 空或 0 且无涨跌幅），保留浮点误差股对齐同花顺口径
        List<Quote> live = quotes.stream()
                .filter(q -> (q.row().volume() != null && q.row().volume() > 0)
                        || (q.changePct() != null && q.changePct() != 0))
                .toList();

        int total = live.size();
        int up = 0;
        int down = 0;
        double totalAmount = 0;
        List<Double> pctValues = new ArrayList<>(total);
        List<Double> turnoverRates = new ArrayList<>();
        for (Quote q : live) {
            double pct = q.changePct() == null ? 0 : q.changePct();
            if (q.changePct() != null) {
                if (pct > 0) {
                    up++;
                } else if (pct < 0) {
                    down++;
                }
                pctValues.add(q.changePct());
            }
            totalAmount += q.row().amount() == null ? 0 : q.row().amount();
            if (q.row().turnoverRate() != null) {
                turnoverRates.add(q.row().turnoverRate());
            }
        }
        int flat = Math.max(0, total - up - down);
        double upPct = pct(up, total);
        double downPct = pct(down, total);
        double avgPct = mean(pctValues);
        double medianPct = median(pctValues);
        long strongUp = pctValues.stream().filter(v -> v >= 0.03).count();
        long strongDown = pctValues.stream().filter(v -> v <= -0.03).count();

        long limitUp = live.stream().filter(q -> q.row().consecutiveLimitUps() > 0).count();
        long limitDown = live.stream().filter(q -> q.row().consecutiveLimitDowns() > 0).count();
        int maxBoards = live.stream().mapToInt(q -> (int) q.row().consecutiveLimitUps()).max().orElse(0);
        long broken = brokenCount(live, latest, prevClose);
        double sealRate = (limitUp + broken) > 0 ? limitUp / (double) (limitUp + broken) * 100 : 0;

        // M129：60 日新高/新低 + 5 日量比族（窗口计算，带缓存；口径见类 javadoc）
        Set<String> liveSymbols = new HashSet<>();
        for (Quote q : live) {
            liveSymbols.add(q.row().symbol());
        }
        MarketWindowStatsExe.WindowStats window = windowStats.stats(latest, liveSymbols);

        List<Map<String, Object>> tiers = buildTiers(live);
        List<Map<String, Object>> boards = buildBoards(live);

        Map<String, Object> trend = buildTrend(latest, total, window);

        double avgTurnover = mean(turnoverRates);
        long highTurnover = turnoverRates.stream().filter(v -> v >= 5).count();
        double avgVolRatio = window.avgVolRatio();
        double highVolPct = pct(window.highVolRatioCount(), total);

        List<Double> indexChanges = new ArrayList<>();
        for (Map<String, Object> o : indices) {
            Object v = o.get("change_pct");
            if (v instanceof Number n) {
                indexChanges.add(n.doubleValue());
            }
        }
        double avgIndexPct = mean(indexChanges);

        List<Map<String, Object>> radar = buildRadar(avgIndexPct, upPct, avgPct, medianPct,
                strongUp, strongDown, total, limitUp, sealRate, maxBoards, tiers, downPct,
                avgVolRatio, highVolPct);
        int emotionScore = (int) Math.round(radar.stream().mapToDouble(r -> ((Number) r.get("value")).doubleValue()).average().orElse(50));
        String emotionLabel = emotionScore >= 70 ? "强势" : emotionScore >= 55 ? "偏暖"
                : emotionScore >= 45 ? "震荡" : emotionScore >= 30 ? "偏冷" : "冰点";

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as_of", latest.toString());
        body.put("quote_status", quoteStatus());
        body.put("indices", indices);
        body.put("breadth", mapOf(
                "total", total, "up", up, "down", down, "flat", flat,
                "up_pct", upPct, "down_pct", downPct,
                "avg_pct", avgPct, "median_pct", medianPct,
                "strong_up", strongUp, "strong_down", strongDown));
        body.put("amount", mapOf(
                "total", totalAmount,
                "avg", total == 0 ? 0 : totalAmount / total));
        body.put("boards", boards);
        body.put("limit", mapOf(
                "limit_up", limitUp, "broken", broken, "failed", 0,
                "limit_down", limitDown, "max_boards", maxBoards,
                "seal_rate", sealRate, "tiers", tiers,
                "sealed_ready", false, "fake_up", 0, "fake_down", 0));
        body.put("distribution", distribution(pctValues));
        body.put("trend", trend);
        body.put("activity", mapOf(
                "avg_turnover", avgTurnover, "high_turnover", highTurnover,
                "high_vol_ratio", highVolPct, "vol_ratio", avgVolRatio));
        body.put("radar", radar);
        body.put("emotion", mapOf("score", emotionScore, "label", emotionLabel));
        body.put("top_gainers", topRows(live, "change_pct", true));
        body.put("top_losers", topRows(live, "change_pct", false));
        body.put("turnover_leaders", topRows(live, "amount", true));
        body.put("active_leaders", topRows(live, "turnover_rate", true));
        body.put("concept_rank", mapOf("leading", List.of(), "lagging", List.of()));
        body.put("industry_rank", mapOf("leading", List.of(), "lagging", List.of()));
        return body;
    }

    private LocalDate resolveLatest(LocalDate asOf) {
        if (asOf == null) {
            return enriched.latestPartitionDate();
        }
        return enriched.partitionDatesDesc().stream()
                .filter(d -> !d.isAfter(asOf))
                .findFirst()
                .orElse(null);
    }

    /** 前一分区的前复权收 map（change_pct 分母；跨分区同库同复权基，等价上游 shift(1)）。 */
    private Map<String, Double> prevAdjustedCloses(LocalDate latest) {
        return enriched.partitionDatesDesc().stream()
                .filter(d -> d.isBefore(latest))
                .findFirst()
                .map(d -> {
                    Map<String, Double> m = new HashMap<>();
                    for (EnrichedRow r : enriched.readPartitionAll(d)) {
                        m.putIfAbsent(r.symbol(), r.close());
                    }
                    return m;
                })
                .orElseGet(Map::of);
    }

    /**
     * trend：aboveMa 计数/比率来自 MarketIndicators（站上均线的口径同源）；
     * new_high/new_low 来自窗口统计（M129 起真算，此前恒 0）。
     */
    private Map<String, Object> buildTrend(LocalDate latest, int total,
                                           MarketWindowStatsExe.WindowStats window) {
        var mi = marketIndicators.readLatest(latest);
        int above5 = 0;
        int above20 = 0;
        int above60 = 0;
        if (mi.isPresent()) {
            var breadth = mi.get().indicators().breadth();
            above5 = breadth.aboveMa5Count();
            above20 = breadth.aboveMa20Count();
            above60 = breadth.aboveMa60Count();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("above_ma5", above5);
        body.put("above_ma20", above20);
        body.put("above_ma60", above60);
        body.put("above_ma5_pct", pct(above5, total));
        body.put("above_ma20_pct", pct(above20, total));
        body.put("above_ma60_pct", pct(above60, total));
        body.put("new_high", window.newHigh());
        body.put("new_low", window.newLow());
        return body;
    }

    /**
     * 炸板家数（M129）：{@code raw_high} 触及涨停价而 {@code raw_close} 未收在涨停价。
     *
     * <p>判定价口径与 {@link LimitStreakCalculator} 的
     * {@code signal_broken_limit_up} 同式：{@code upPrice = limitPrice(prevRef, pct, true)
     * − TOUCH_TOLERANCE}。prevRef 用「前分区前复权收 × 今日 raw/前复权比」还原——
     * 同库同复权基下等于 {@code prevRaw × F(prev)/F(today)}（除权参考价），常态退化为
     * 原始昨收。该式已用 2026-11-20 全市场 5545 只对拍落盘
     * {@code consecutive_limit_ups}：涨停判定 30/30 零差异，炸板 14 家。
     *
     * <p>参考价不可得（新股首日/停牌缺口/价格非正）与上市初期无涨跌幅窗口的标的
     * <b>不判定</b>（缺料不臆造，ADR-0003）。
     */
    private long brokenCount(List<Quote> live, LocalDate latest, Map<String, Double> prevAdjusted) {
        Map<String, ParquetInstrumentsRepository.InstrumentRow> catalog = instruments.all();
        Map<String, LocalDate> recentListings = recentListings(live, latest, catalog);
        Map<String, Integer> dayRanks = recentListings.isEmpty()
                ? Map.of() : recentDayRanks(recentListings, latest);
        long broken = 0;
        for (Quote q : live) {
            EnrichedRow r = q.row();
            Double prev = prevAdjusted.get(r.symbol());
            if (prev == null || prev <= 0
                    || r.close() <= 0 || r.rawClose() <= 0 || r.rawHigh() <= 0) {
                continue;
            }
            LocalDate listing = recentListings.get(r.symbol());
            if (listing != null && PriceLimits.isNoLimitDay(r.symbol(), listing, latest,
                    dayRanks.get(r.symbol()))) {
                continue;
            }
            ParquetInstrumentsRepository.InstrumentRow inst = catalog.get(r.symbol());
            double pct = PriceLimits.priceLimitPct(r.symbol(), latest,
                    PriceLimits.isRiskWarningName(inst == null ? null : inst.name()));
            double prevRef = prev * r.rawClose() / r.close();
            double upPrice = PriceLimits.limitPrice(prevRef, pct, true)
                    - LimitStreakCalculator.TOUCH_TOLERANCE;
            if (r.rawHigh() >= upPrice && r.rawClose() < upPrice) {
                broken++;
            }
        }
        return broken;
    }

    /** 上市初期无涨跌幅窗口可能覆盖 latest 的标的 → 上市日（正常日为 0 条，零额外读盘）。 */
    private Map<String, LocalDate> recentListings(
            List<Quote> live, LocalDate latest,
            Map<String, ParquetInstrumentsRepository.InstrumentRow> catalog) {
        Map<String, LocalDate> out = new HashMap<>();
        for (Quote q : live) {
            String symbol = q.row().symbol();
            ParquetInstrumentsRepository.InstrumentRow inst = catalog.get(symbol);
            LocalDate listing = inst == null ? null
                    : EnrichedUpdateExe.parseListingDate(inst.listingDate());
            if (listing == null || latest.isBefore(listing)
                    || PriceLimits.noLimitWindowDays(symbol, listing) == 0
                    || ChronoUnit.DAYS.between(listing, latest) >= RECENT_LISTING_MARGIN_DAYS) {
                continue;
            }
            out.put(symbol, listing);
        }
        return out;
    }

    /** 近期上市标的的 dayRank（= 上市日起该标的有落盘行的分区数，含当日；与上游精确门控同语义）。 */
    private Map<String, Integer> recentDayRanks(Map<String, LocalDate> recent, LocalDate latest) {
        LocalDate from = recent.values().stream().min(Comparator.naturalOrder()).orElse(latest);
        Map<String, Integer> ranks = new HashMap<>();
        for (LocalDate date : enriched.partitionDatesDesc()) {
            if (date.isAfter(latest)) {
                continue;
            }
            if (date.isBefore(from)) {
                break;
            }
            for (EnrichedRow row : enriched.readPartitionAll(date)) {
                if (recent.containsKey(row.symbol())) {
                    ranks.merge(row.symbol(), 1, Integer::sum);
                }
            }
        }
        return ranks;
    }

    /** 连板梯队：boards 降序，每档 amount 降序 top5。 */
    private List<Map<String, Object>> buildTiers(List<Quote> quotes) {
        Map<Long, List<Map<String, Object>>> byBoards = new TreeMap<>(Comparator.reverseOrder());
        for (Quote q : quotes) {
            EnrichedRow r = q.row();
            long n = r.consecutiveLimitUps();
            if (n <= 0) {
                continue;
            }
            Map<String, Object> stock = new LinkedHashMap<>();
            stock.put("symbol", r.symbol());
            stock.put("name", nameOf(r.symbol()));
            stock.put("amount", r.amount() == null ? 0.0 : r.amount());
            byBoards.computeIfAbsent(n, k -> new ArrayList<>()).add(stock);
        }
        List<Map<String, Object>> tiers = new ArrayList<>();
        for (var e : byBoards.entrySet()) {
            List<Map<String, Object>> stocks = e.getValue().stream()
                    .sorted(Comparator.comparingDouble(s -> -((Number) s.get("amount")).doubleValue()))
                    .limit(5)
                    .toList();
            Map<String, Object> tier = new LinkedHashMap<>();
            tier.put("boards", e.getKey());
            tier.put("count", e.getValue().size());
            tier.put("stocks", stocks);
            tiers.add(tier);
        }
        return tiers;
    }

    /** 板块=代码前缀语义（上游 _board）：按 amount 降序。 */
    private List<Map<String, Object>> buildBoards(List<Quote> quotes) {
        Map<String, Map<String, Object>> byBoard = new LinkedHashMap<>();
        for (Quote q : quotes) {
            EnrichedRow r = q.row();
            String board = boardOf(r.symbol());
            Map<String, Object> item = byBoard.computeIfAbsent(board, b -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("board", b);
                m.put("count", 0);
                m.put("up", 0);
                m.put("down", 0);
                m.put("amount", 0.0);
                return m;
            });
            item.put("count", (int) item.get("count") + 1);
            double change = q.changePct() == null ? 0 : q.changePct();
            if (change > 0) {
                item.put("up", (int) item.get("up") + 1);
            } else if (change < 0) {
                item.put("down", (int) item.get("down") + 1);
            }
            item.put("amount", (double) item.get("amount") + (r.amount() == null ? 0 : r.amount()));
        }
        List<Map<String, Object>> boards = byBoard.values().stream()
                .sorted(Comparator.comparingDouble(b -> -((Double) b.get("amount"))))
                .toList();
        for (Map<String, Object> b : boards) {
            int count = (int) b.get("count");
            b.put("up_pct", pct((int) b.get("up"), count == 0 ? 1 : count));
        }
        return boards;
    }

    /** radar 六维（指数/赚钱/量能/投机/抗跌/主线），_score 权重逐条对齐上游。 */
    private List<Map<String, Object>> buildRadar(double avgIndexPct, double upPct, double avgPct,
                                                 double medianPct, long strongUp, long strongDown,
                                                 int total, long limitUp, double sealRate, int maxBoards,
                                                 List<Map<String, Object>> tiers, double downPct,
                                                 double avgVolRatio, double highVolPct) {
        double strongDiffPct = total > 0 ? (strongUp - strongDown) / (double) total * 100 : 0;
        long tier2Count = tiers.stream().filter(t -> ((Number) t.get("boards")).intValue() >= 2)
                .mapToLong(t -> ((Number) t.get("count")).longValue()).sum();
        List<Map<String, Object>> radar = new ArrayList<>();
        radar.add(rad("index", "指数", score(avgIndexPct, -2.5, 2.5)));
        radar.add(rad("profit", "赚钱", (int) Math.round(
                score(upPct, 20, 80) * 0.45 + score(avgPct, -0.02, 0.02) * 0.25
                        + score(medianPct, -0.02, 0.02) * 0.20 + score(strongDiffPct, -8, 8) * 0.10)));
        // M129：量能维改用真值（平均量比 / 放量股占比），权重区间对齐上游 emotion_score
        radar.add(rad("money", "量能", (int) Math.round(
                score(avgVolRatio, 0.6, 1.8) * 0.70 + score(highVolPct, 2, 12) * 0.30)));
        radar.add(rad("speculation", "投机", (int) Math.round(
                score(limitUp, 5, 90) * 0.25 + score(sealRate, 30, 85) * 0.35
                        + score(maxBoards, 1, 8) * 0.25 + score(tier2Count, 0, 30) * 0.15)));
        radar.add(rad("resilience", "抗跌", 100 - (int) Math.round(
                score(downPct, 20, 80) * 0.55 + score(strongDown / (double) Math.max(total, 1) * 100, 1, 12) * 0.45)));
        // concept/industry_rank 空 → mainline_items 空 → 恒 50（上游同分支）
        radar.add(rad("mainline", "主线", 50));
        return radar;
    }

    /** 涨跌幅 8 分带（小数边界；分母=有涨跌幅家数）。 */
    private List<Map<String, Object>> distribution(List<Double> pctValues) {
        record Band(String label, Double low, Double high) {}
        List<Band> bands = List.of(
                new Band("<-5%", null, -0.05),
                new Band("-5~-3%", -0.05, -0.03),
                new Band("-3~-1%", -0.03, -0.01),
                new Band("-1~0%", -0.01, 0.0),
                new Band("0~1%", 0.0, 0.01),
                new Band("1~3%", 0.01, 0.03),
                new Band("3~5%", 0.03, 0.05),
                new Band(">5%", 0.05, null));
        double total = pctValues.isEmpty() ? 1 : pctValues.size();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Band b : bands) {
            long count = pctValues.stream().filter(v -> {
                if (b.low() == null) {
                    return v < b.high();
                }
                if (b.high() == null) {
                    return v >= b.low();
                }
                return v >= b.low() && v < b.high();
            }).count();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("label", b.label());
            row.put("count", count);
            row.put("pct", count / total * 100);
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> topRows(List<Quote> quotes, String key, boolean descending) {
        record Top(EnrichedRow row, Double pct) {}
        List<Top> candidates = new ArrayList<>();
        for (Quote q : quotes) {
            EnrichedRow r = q.row();
            Double primary = switch (key) {
                case "change_pct" -> q.changePct();
                case "amount" -> r.amount();
                case "turnover_rate" -> r.turnoverRate();
                default -> null;
            };
            if (primary != null) {
                candidates.add(new Top(r, q.changePct()));
            }
        }
        Comparator<Top> cmp = Comparator.comparingDouble((Top t) ->
                switch (key) {
                    case "change_pct" -> t.pct() == null ? 0 : t.pct();
                    case "amount" -> t.row().amount() == null ? 0 : t.row().amount();
                    default -> t.row().turnoverRate() == null ? 0 : t.row().turnoverRate();
                });
        if (descending) {
            candidates.sort(cmp.reversed());
        } else {
            candidates.sort(cmp);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Top t : candidates.subList(0, Math.min(8, candidates.size()))) {
            EnrichedRow r = t.row();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("symbol", r.symbol());
            row.put("name", nameOf(r.symbol()));
            row.put("close", r.close());
            row.put("change_pct", t.pct());
            row.put("amount", r.amount());
            row.put("turnover_rate", r.turnoverRate());
            row.put("board", boardOf(r.symbol()));
            out.add(row);
        }
        return out;
    }

    private Map<String, Object> quoteStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", false);
        body.put("running", false);
        body.put("quote_age_ms", null);
        body.put("is_trading_hours", poller.isTradingHoursNow());
        return body;
    }

    /** 空库 zero-shape（上游无数据日同形，200 放行不报错）。 */
    private Map<String, Object> zeroShape(List<Map<String, Object>> indices) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as_of", null);
        body.put("quote_status", quoteStatus());
        body.put("indices", indices);
        body.put("breadth", mapOf("total", 0, "up", 0, "down", 0, "flat", 0,
                "up_pct", 0.0, "down_pct", 0.0, "avg_pct", 0.0, "median_pct", 0.0,
                "strong_up", 0, "strong_down", 0));
        body.put("amount", mapOf("total", 0.0, "avg", 0.0));
        body.put("boards", List.of());
        body.put("limit", mapOf("limit_up", 0, "broken", 0, "failed", 0, "limit_down", 0,
                "max_boards", 0, "seal_rate", 0.0, "tiers", List.of(),
                "sealed_ready", false, "fake_up", 0, "fake_down", 0));
        body.put("distribution", List.of());
        body.put("trend", mapOf("above_ma5", 0, "above_ma20", 0, "above_ma60", 0,
                "above_ma5_pct", 0.0, "above_ma20_pct", 0.0, "above_ma60_pct", 0.0,
                "new_high", 0, "new_low", 0));
        body.put("activity", mapOf("avg_turnover", 0.0, "high_turnover", 0,
                "high_vol_ratio", 0.0, "vol_ratio", 1.0));
        body.put("radar", List.of());
        body.put("emotion", mapOf("score", 50, "label", "暂无"));
        body.put("top_gainers", List.of());
        body.put("top_losers", List.of());
        body.put("turnover_leaders", List.of());
        body.put("active_leaders", List.of());
        body.put("concept_rank", mapOf("leading", List.of(), "lagging", List.of()));
        body.put("industry_rank", mapOf("leading", List.of(), "lagging", List.of()));
        return body;
    }

    /** 上游 _board：北交所/创业板/科创板/沪主板/深主板/其他。M137：创业板补 302 段（上游 matrix.py 板块前缀扩容对偶，与 PriceLimits.GEM_PREFIXES 同口径）。 */
    static String boardOf(String symbol) {
        if (symbol.endsWith(".BJ")) {
            return "北交所";
        }
        if (symbol.startsWith("300") || symbol.startsWith("301") || symbol.startsWith("302")) {
            return "创业板";
        }
        if (symbol.startsWith("688") || symbol.startsWith("689")) {
            return "科创板";
        }
        if (symbol.endsWith(".SH")) {
            return "沪主板";
        }
        if (symbol.endsWith(".SZ")) {
            return "深主板";
        }
        return "其他";
    }

    /** 上游 _score：值域线性映射 [0,100]；域非法恒 50。 */
    static int score(double value, double low, double high) {
        if (high <= low) {
            return 50;
        }
        return Math.max(0, Math.min(100, (int) Math.round((value - low) / (high - low) * 100)));
    }

    /** 名称解析：instruments 名称面 → symbol 兜底（零编造：无真名不臆造）。 */
    private String nameOf(String symbol) {
        return instruments.namesBySymbol(List.of(symbol)).get(symbol);
    }

    private static Map<String, Object> rad(String key, String label, int value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("value", value);
        return m;
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static double pct(long part, int total) {
        return total == 0 ? 0 : part / (double) total * 100;
    }

    private static double mean(List<Double> values) {
        return values.isEmpty() ? 0 : values.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    private static double median(List<Double> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Double> sorted = values.stream().sorted().toList();
        return sorted.get(sorted.size() / 2);
    }
}
