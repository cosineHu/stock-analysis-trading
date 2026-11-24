package com.cosine.stock.app.monitor;

import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.PriceLimits;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.domain.monitor.AbnormalMoves;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.stereotype.Component;

/**
 * 异动监控视图（票 M3-07，api-contract §2.7 双端点）：TSP app/services/
 * abnormal_moves.py {@code build_overview}/{@code build_intraday} +
 * app/api/abnormal.py 端点语义镜像（port-trace 同票登记）。
 *
 * <p><b>无状态设计（声明）</b>：端点侧独立计算——enriched 日频窗口（最新
 * 分区装载一次）+ 盘中快照缓存（活值覆盖），不读引擎内存态（abnormalStates/
 * 序列），引擎未开启时端点照常可用（与 TSP 服务侧独立计算同构）。票06
 * {@link AbnormalMoves} 纯函数承担全部检测口径（板块阈值表/接近度/状态
 * 分界），本类只做编排与响应装配，不重写检测。
 *
 * <p><b>overview</b>（GET /api/abnormal/overview，min_closeness 默认 0.5/
 * limit 默认 200）：3d/10d/30d 累计涨跌幅（近似口径——基准指数日频面未接线，
 * TSP deviate_Nd 为个股−指数动量，本仓裸动量 + 声明，票06 同口径）→
 * 六类接近度 → max_closeness 过滤/排序 → status 分界（≥1 triggered /
 * ≥0.7 edge / watch）。enriched 未含今日（includes_today=false，盘中）时
 * 叠加快照实时涨跌（TSP rt_delta 同款，bench 项=0——指数实时面未接线）。
 *
 * <p><b>intraday</b>（GET /api/abnormal/intraday，limit 默认 500）：TSP
 * 信号列聚合的等价实现——本仓 enriched 无 signal_* 落盘列，七类信号由
 * 日频行 + 板块涨跌幅限制逐行推导（TSP pipeline 同款条件）：limit_up/
 * limit_down=连板计数&gt;0；broken=最高价曾触涨停价(±0.005)且未封住；
 * recovery=最低价曾触跌停价且未跌停且收阳；new_high/new_low=收盘价创
 * 60 日（收盘价窗）新高/新低；volume_surge=量比≥2。行序=信号优先级
 * （limit_up&gt;broken&gt;recovery&gt;limit_down&gt;new_high&gt;new_low&gt;
 * volume_surge），同级 |涨跌幅| 降序；counts 供前端筛选 chips（全键产出）。
 * 信号面为 enriched 日频终态口径（TSP 为盘中刷新的 enriched，本仓盘中
 * 活值仅覆盖展示列 close/change_pct/amplitude/name——声明）；票06 引擎内
 * 的盘中六类标签（30 分钟窗幅度/相邻采样速度）依赖引擎轮询序列态，不在
 * 本无状态端点复现（属 abnormal 规则事件面，不属本端点契约词表）。
 *
 * <p>形状 = vendored api.ts L853-889 消费（AbnormalOverview/AbnormalRow/
 * AbnormalIntradayPayload）；未接线键如实 null/0：bench_rt_pct=0.0（指数
 * 实时面未接线）、name=快照名 → instruments 目录名 → symbol 三级兜底
 * （1033a9adc 起，目录缺失回退 symbol，不产出 null）、
 * turnover_rate=null（未接线列）。
 */
@Component
public class AbnormalViewExe {

    /** overview rows 上限（TSP Query le=1000）。 */
    public static final int OVERVIEW_MAX_LIMIT = 1000;
    /** intraday rows 上限（TSP Query le=2000）。 */
    public static final int INTRADAY_MAX_LIMIT = 2000;
    /** 破板/翘板触价容差（TSP pipeline ±0.005 元镜像）。 */
    static final double TOUCH_TOLERANCE = 0.005;
    /** 放量信号量比阈值（TSP signal_volume_surge ≥ 2.0 镜像）。 */
    static final double VOLUME_SURGE_RATIO = 2.0;
    /** new_high/new_low 收盘价滚动窗（TSP rolling 60 镜像）。 */
    static final int NEW_EXTREME_WINDOW = 60;
    /** 日频收盘序列长度上限（30d 窗口需求 = 31 根，MonitorEngineExe 同参）。 */
    static final int MAX_CLOSES = 31;

    /** TSP 信号优先级（limit_up > broken > recovery > limit_down > 新高 > 新低 > 放量）。 */
    static final List<String> INTRADAY_SIGNALS = List.of(
            "limit_up", "broken", "recovery", "limit_down",
            "new_high", "new_low", "volume_surge");

    private final ParquetEnrichedRepository enrichedRepository;
    private final ScreenerMarketView marketView;
    private final SnapshotCache snapshotCache;
    private final ParquetInstrumentsRepository instruments;
    private final Clock clock;
    private final TradingCalendar tradingCalendar;

    public AbnormalViewExe(ParquetEnrichedRepository enrichedRepository,
                           ScreenerMarketView marketView,
                           SnapshotCache snapshotCache,
                           ParquetInstrumentsRepository instruments,
                           Clock clock,
                           TradingCalendar tradingCalendar) {
        this.enrichedRepository = enrichedRepository;
        this.marketView = marketView;
        this.snapshotCache = snapshotCache;
        this.instruments = instruments;
        this.clock = clock;
        this.tradingCalendar = tradingCalendar;
    }

    // ─────────────────────────────────────────────── overview

    /**
     * 异动边缘总览（TSP build_overview 镜像）：规则表 + 按接近度排序个股。
     * counts 于 limit 截断前统计（TSP 同序）；min_closeness=0.5 观察 /
     * 0.7 边缘 / 1.0 已触发（TSP docstring 同语义）。
     */
    public Map<String, Object> overview(double minCloseness, int limit) {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate asOf = enrichedRepository.latestPartitionDate();
        boolean includesToday = includesTodayGate(asOf);
        Map<String, SnapshotQuote> snapshots = snapshotIndex();
        int triggered = 0;
        int edge = 0;
        int watch = 0;
        if (asOf != null) {
            Map<String, List<StrategyBar>> windows = marketView.loadAllWindows(asOf);
            // 名称面（用户反馈 2026-09-13）：快照缺失时回退 instruments 真名（不造名）
            Map<String, String> catalogNames =
                    instruments.namesBySymbol(windows.keySet());
            for (Map.Entry<String, List<StrategyBar>> entry : windows.entrySet()) {
                String symbol = entry.getKey();
                StrategyWindow window = ScreenerMarketView.prefixWindow(symbol, entry.getValue(), asOf);
                if (window.isEmpty() || !window.latest().date().equals(asOf)) {
                    continue;   // 评估日对齐（同引擎 dayBars 口径）
                }
                StrategyBar bar = window.latest();
                SnapshotQuote snapshot = snapshots.get(symbol);
                String name = snapshot != null && snapshot.name() != null ? snapshot.name()
                        : catalogNames.get(symbol);
                Double livePct = snapshot != null && snapshot.changePct() != null
                        ? snapshot.changePct() / 100.0 : null;
                Double rtPct = includesToday ? bar.changePct()
                        : (livePct != null ? livePct : bar.changePct());
                // 实时叠加（TSP rt_delta 同位）：仅盘中（enriched 未含今日）且有快照
                // 活值时叠加今日实时涨跌；bench 项=0（指数实时面未接线，声明）。
                // 无快照不拿 enriched change_pct 充当「今日」——那是已完成交易日、
                // 已在窗口动量内（叠加即重复计数）
                double rtDelta = !includesToday && livePct != null ? livePct : 0.0;

                Map<String, AbnormalMoves.WindowStat> daily =
                        AbnormalMoves.dailyWindows(tailCloses(window), symbol);
                Map<String, Object> windowsOut = new LinkedHashMap<>();
                double maxCloseness = 0.0;
                double[][] thresholds = AbnormalMoves.thresholdsFor(symbol);
                for (int i = 0; i < AbnormalMoves.WINDOWS.size(); i++) {
                    AbnormalMoves.WindowStat stat = daily.get(AbnormalMoves.WINDOWS.get(i));
                    if (stat == null) {
                        continue;   // 缺历史：该窗口不产出（不补零）
                    }
                    double live = stat.value() + rtDelta;   // TSP live = hist_dev + rt_delta
                    Double up = thresholds[i][0];
                    Double down = thresholds[i][1];
                    AbnormalMoves.WindowStat liveStat =
                            AbnormalMoves.windowStat(stat.window(), live, up, down);
                    if (liveStat == null) {
                        continue;
                    }
                    windowsOut.put(liveStat.window(), windowJson(liveStat));
                    maxCloseness = Math.max(maxCloseness, liveStat.closeness());
                }
                if (windowsOut.isEmpty() || maxCloseness < minCloseness) {
                    continue;   // TSP 同门：无窗口/低于观察线剔除
                }
                String status = AbnormalMoves.statusOf(maxCloseness);
                switch (status) {
                    case AbnormalMoves.STATUS_TRIGGERED -> triggered++;
                    case AbnormalMoves.STATUS_EDGE -> edge++;
                    default -> watch++;
                }
                rows.add(rowJson(symbol, name, bar, snapshot, rtPct, windowsOut,
                        round4(maxCloseness), status));
            }
        }
        rows.sort((a, b) -> {
            int byCloseness = Double.compare((double) b.get("_max"), (double) a.get("_max"));
            return byCloseness != 0 ? byCloseness
                    : String.valueOf(a.get("symbol")).compareTo(String.valueOf(b.get("symbol")));
        });
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("triggered", triggered);
        counts.put("edge", edge);
        counts.put("watch", watch);
        rows.forEach(r -> r.remove("_max"));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("asof", clock.millis() / 1000.0);   // TSP time.time() 秒制
        payload.put("cache_date", asOf == null ? null : asOf.toString());
        payload.put("bench_rt_pct", 0.0);   // 指数实时面未接线（TSP 缺数据同值，声明）
        payload.put("includes_today", includesToday);
        payload.put("rules", rulesMeta());
        payload.put("counts", counts);
        payload.put("rows", rows.subList(0, Math.min(limit, rows.size())));
        return payload;
    }

    /** 单行（AbnormalRow 形状，api.ts L840-851 消费键）。 */
    private static Map<String, Object> rowJson(String symbol, String name, StrategyBar bar,
                                               SnapshotQuote snapshot, Double rtPct,
                                               Map<String, Object> windows, double maxCloseness,
                                               String status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", symbol);
        row.put("name", name);
        row.put("board", AbnormalMoves.boardOf(symbol));
        row.put("st", AbnormalMoves.isStName(name));
        // close：盘中（enriched 未含今日）用快照活值，盘后 enriched 终态（TSP 读列同位）
        row.put("close", snapshot != null && snapshot.lastPrice() != null
                ? snapshot.lastPrice() : bar.close());
        row.put("rt_pct", rtPct);
        row.put("windows", windows);
        row.put("max_closeness", maxCloseness);
        row.put("status", status);
        row.put("_max", maxCloseness);   // 排序键（响应前移除）
        return row;
    }

    private static Map<String, Object> windowJson(AbnormalMoves.WindowStat stat) {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("value", round4(stat.value()));
        w.put("threshold", stat.threshold());
        w.put("closeness", round4(stat.closeness()));
        return w;
    }

    /** 规则表元数据（TSP RULES_META 镜像：阈值取自 AbnormalMoves 板块表单源）。 */
    static List<Map<String, Object>> rulesMeta() {
        List<Map<String, Object>> rules = new ArrayList<>();
        rules.add(ruleMeta("主板", "600000.SH",
                "3日±20% 异常波动; 严重异常波动 10日+100%(-50%) / 30日+200%(-70%), "
                        + "负向更严; 2026-07-06 起风险警示(ST)股票同口径 (原±15%特别规定已废止)"));
        rules.add(ruleMeta("创业板/科创板", "300001.SZ", "20%涨跌幅板块, 3日±30%"));
        rules.add(ruleMeta("北交所", "830001.BJ", "30%涨跌幅板块, 3日±40%"));
        return rules;
    }

    private static Map<String, Object> ruleMeta(String board, String representative, String note) {
        double[][] table = AbnormalMoves.thresholdsFor(representative);
        Map<String, Object> thresholds = new LinkedHashMap<>();
        for (int i = 0; i < AbnormalMoves.WINDOWS.size(); i++) {
            Map<String, Object> pair = new LinkedHashMap<>();
            pair.put("up", table[i][0]);
            pair.put("down", table[i][1]);
            thresholds.put(AbnormalMoves.WINDOWS.get(i), pair);
        }
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("board", board);
        rule.put("st", false);
        rule.put("thresholds", thresholds);
        rule.put("note", note);
        return rule;
    }

    // ─────────────────────────────────────────────── intraday

    /**
     * 盘中异动（TSP build_intraday 镜像）：七类信号命中行 + 计数。
     * counts 于 limit 截断前统计（TSP 同序）；空 enriched → 空载荷
     * （cache_date=null, counts={}, rows=[]——TSP empty 同形）。
     */
    public Map<String, Object> intraday(int limit) {
        Map<String, Object> payload = new LinkedHashMap<>();
        LocalDate asOf = enrichedRepository.latestPartitionDate();
        if (asOf == null) {
            payload.put("cache_date", null);
            payload.put("counts", Map.of());
            payload.put("rows", List.of());
            return payload;
        }
        Map<String, List<StrategyBar>> windows = marketView.loadAllWindows(asOf);
        Map<String, SnapshotQuote> snapshots = snapshotIndex();
        Map<String, String> catalogNames = instruments.namesBySymbol(windows.keySet());
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String key : INTRADAY_SIGNALS) {
            counts.put(key, 0);
        }
        for (Map.Entry<String, List<StrategyBar>> entry : windows.entrySet()) {
            String symbol = entry.getKey();
            StrategyWindow window = ScreenerMarketView.prefixWindow(symbol, entry.getValue(), asOf);
            if (window.isEmpty() || !window.latest().date().equals(asOf)) {
                continue;
            }
            StrategyBar bar = window.latest();
            SnapshotQuote snapshot = snapshots.get(symbol);
            String name = snapshot != null && snapshot.name() != null ? snapshot.name()
                    : catalogNames.get(symbol);
            List<String> signals = detectSignals(symbol, window, bar, name);
            if (signals.isEmpty()) {
                continue;
            }
            for (String signal : signals) {
                counts.merge(signal, 1, Integer::sum);
            }
            rows.add(intradayRow(symbol, name, window, bar, snapshot, signals));
        }
        rows.sort((a, b) -> {
            int byPrio = Integer.compare((int) a.get("_prio"), (int) b.get("_prio"));
            if (byPrio != 0) {
                return byPrio;
            }
            double pa = Math.abs(a.get("change_pct") instanceof Number n ? n.doubleValue() : 0.0);
            double pb = Math.abs(b.get("change_pct") instanceof Number n ? n.doubleValue() : 0.0);
            return Double.compare(pb, pa);   // 同级 |涨跌幅| 降序（TSP 镜像）
        });
        payload.put("cache_date", asOf.toString());
        payload.put("counts", counts);
        payload.put("rows", rows.subList(0, Math.min(limit, rows.size()))
                .stream().map(r -> { r.remove("_prio"); return r; }).toList());
        return payload;
    }

    /**
     * 七类信号判定（TSP pipeline 条件镜像，见类 javadoc）；定义序 = 优先级序，
     * _prio = 命中信号最小序（TSP min(_INTRADAY_PRIORITY) 同构）。
     */
    private static List<String> detectSignals(String symbol, StrategyWindow window,
                                              StrategyBar bar, String name) {
        boolean limitUp = bar.consecutiveLimitUps() > 0;
        boolean limitDown = bar.consecutiveLimitDowns() > 0;
        boolean broken = false;
        boolean recovery = false;
        if (window.size() >= 2) {
            double prevRaw = window.bar(1).rawClose();
            if (prevRaw > 0) {
                LocalDate day = bar.date();
                boolean st = PriceLimits.isRiskWarningName(name);
                double up = PriceLimits.limitPrice(prevRaw,
                        PriceLimits.priceLimitPct(symbol, day, st), true);
                double down = PriceLimits.limitPrice(prevRaw,
                        PriceLimits.priceLimitPct(symbol, day, st), false);
                // 炸板：最高价曾触及涨停价(±0.005)且最终未封住（TSP signal_broken_limit_up）
                broken = !limitUp && bar.enriched().rawHigh() > 0
                        && bar.enriched().rawHigh() >= up - TOUCH_TOLERANCE;
                // 跌停翘板：最低价曾触跌停价、最终未跌停且收阳（signal_limit_down_recovery）
                recovery = !limitDown && bar.enriched().rawLow() > 0
                        && bar.enriched().rawLow() <= down + TOUCH_TOLERANCE
                        && bar.close() > bar.open();
            }
        }
        boolean newHigh = false;
        boolean newLow = false;
        if (window.size() >= NEW_EXTREME_WINDOW) {
            double maxClose = Double.NEGATIVE_INFINITY;
            double minClose = Double.POSITIVE_INFINITY;
            for (int i = 0; i < NEW_EXTREME_WINDOW; i++) {
                double close = window.bar(i).close();
                maxClose = Math.max(maxClose, close);
                minClose = Math.min(minClose, close);
            }
            newHigh = bar.close() >= maxClose;   // TSP close >= rolling_max(60)（含当日）
            newLow = bar.close() <= minClose;
        }
        Double volRatio = bar.volRatio5d();
        boolean volumeSurge = volRatio != null && volRatio >= VOLUME_SURGE_RATIO;

        List<String> signals = new ArrayList<>(INTRADAY_SIGNALS.size());
        if (limitUp) {
            signals.add("limit_up");
        }
        if (broken) {
            signals.add("broken");
        }
        if (recovery) {
            signals.add("recovery");
        }
        if (limitDown) {
            signals.add("limit_down");
        }
        if (newHigh) {
            signals.add("new_high");
        }
        if (newLow) {
            signals.add("new_low");
        }
        if (volumeSurge) {
            signals.add("volume_surge");
        }
        return signals;
    }

    /** 盘中行（AbnormalIntradayRow 形状，api.ts L870-882 消费键；null 保留）。 */
    private static Map<String, Object> intradayRow(String symbol, String name,
                                                   StrategyWindow window, StrategyBar bar,
                                                   SnapshotQuote snapshot, List<String> signals) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("symbol", symbol);
        row.put("name", name);
        // 盘中活值覆盖（close/change_pct），enriched 终态兜底（类 javadoc 声明）
        row.put("close", snapshot != null && snapshot.lastPrice() != null
                ? snapshot.lastPrice() : bar.close());
        Double changePct = snapshot != null && snapshot.changePct() != null
                ? snapshot.changePct() / 100.0 : bar.changePct();
        row.put("change_pct", changePct);
        row.put("amplitude", amplitudeOf(window, bar, snapshot));
        row.put("vol_ratio_5d", bar.volRatio5d());
        row.put("turnover_rate", bar.turnoverRate());
        row.put("consecutive_limit_ups", bar.consecutiveLimitUps());
        row.put("signals", signals);
        int prio = INTRADAY_SIGNALS.size();
        for (String signal : signals) {
            prio = Math.min(prio, INTRADAY_SIGNALS.indexOf(signal));
        }
        row.put("_prio", prio);
        return row;
    }

    /** 日振幅 (最高−最低)/昨收（TSP amplitude 镜像）：快照活值优先、enriched 兜底、缺失 null。 */
    private static Double amplitudeOf(StrategyWindow window, StrategyBar bar,
                                      SnapshotQuote snapshot) {
        if (snapshot != null && snapshot.high() != null && snapshot.low() != null
                && snapshot.prevClose() != null && snapshot.prevClose() > 0) {
            return (snapshot.high() - snapshot.low()) / snapshot.prevClose();
        }
        if (window.size() >= 2) {
            double prevClose = window.bar(1).close();
            if (prevClose > 0) {
                return (bar.high() - bar.low()) / prevClose;
            }
        }
        return null;
    }

    // ─────────────────────────────────────────────── 辅助

    /** 窗口末段收盘序列（升序、≤31 根——30d 窗口需求 +1；MonitorEngineExe 同构）。 */
    private static double[] tailCloses(StrategyWindow window) {
        int size = window.size();
        int take = Math.min(size, MAX_CLOSES);
        double[] out = new double[take];
        for (int i = 0; i < take; i++) {
            out[take - 1 - i] = window.bar(i).close();
        }
        return out;
    }

    private Map<String, SnapshotQuote> snapshotIndex() {
        Map<String, SnapshotQuote> index = new TreeMap<>();
        for (SnapshotQuote quote : snapshotCache.values()) {
            index.put(quote.symbol(), quote);
        }
        return index;
    }

    /**
     * includesToday 周末/休市闸（上游 _is_closed_session + weekday>=5 对偶）：
     * 返回 true = 窗口已含「今日」涨跌、不再叠实时 rt_delta。
     *
     * <p>M137 修：判定次序对齐上游 abnormal_moves.py:209-211——<b>非交易日先判</b>。
     * 此前 {@code asOf.isBefore(today)} 先短路返回 false，周末/节假日（asOf=最近
     * 交易日 &lt; today）恰落入该分支 → rtDelta 叠 livePct → 上一交易日的涨跌在
     * deviate 窗口里<b>算两遍</b>（该涨跌已是窗口末根并计入 stat.value()；上游注释
     * 「再叠一次就是把最近交易日涨跌算两遍」，JVM 跨周末持有 SnapshotCache 即复现）。
     * 交易日分支（asOf==today 不叠 / asOf 早于 today 且今日开市才叠）不变。
     */
    boolean includesTodayGate(LocalDate asOf) {
        if (asOf == null) {
            return false;
        }
        LocalDate today = cnToday();
        String weekday = today.getDayOfWeek().name();
        if ("SATURDAY".equals(weekday) || "SUNDAY".equals(weekday)) {
            return true;
        }
        boolean tradingToday = tradingCalendar == null
                || tradingCalendar.tradingDays().map(days -> days.contains(today)).orElse(true);
        if (!tradingToday) {
            return true;
        }
        return !asOf.isBefore(today);
    }

    private LocalDate cnToday() {
        return ZonedDateTime.now(clock)
                .withZoneSameInstant(MarketSessions.CN_TZ)
                .toLocalDate();
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
