package com.cosine.stock.app.track;

import com.cosine.stock.app.backtest.BacktestMarketView;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.TrackErrors;
import com.cosine.stock.domain.backtest.MatcherConfig;
import com.cosine.stock.domain.backtest.SimResult;
import com.cosine.stock.domain.backtest.SimulationOptions;
import com.cosine.stock.domain.backtest.StrategyBacktestService;
import com.cosine.stock.domain.backtest.StrategyBacktestService.Range;
import com.cosine.stock.domain.backtest.TradeRecord;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.storage.track.TrackRepository;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.SignalInsert;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.TrackRegistrationRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 注册跟踪增量模拟执行（票 M4-09）：复用 portfolio 路径
 * （{@link StrategyBacktestService}，票01/02 口径）对注册区间做全区间重跑，
 * 只落「未记账日」的点。
 *
 * <p><b>增量口径裁量（声明，工单验收「口径一致为最高优先」）</b>：引擎为无状态
 * 闭区间模拟（持仓/现金/pending_exit 均为运行内部态，无断点续跑面），逐日独立
 * 跑无法保持持仓连续性。本实现取「<b>每次回调全区间重跑 [起始日, tradeDate] +
 * 只落未记账点</b>」：同一引擎、同一面板、同一撮合配置——
 * <ul>
 *   <li>首次回调（无记账）→ 回补全部历史点（工单「首注册日回补历史区间」）；</li>
 *   <li>常规回调 → 仅追加当日一点（「其后每日追加一日」）；</li>
 *   <li>管道缺跑数日 → 缺口日一并补齐（全区间重跑天然修复）；</li>
 *   <li>同交易日重跑 → 仅当日点 upsert 覆盖（{@code saveDailyRun} 幂等键
 *       (registration_id, trade_date)，信号同事务替换——「数据修复重跑覆盖当日点」，
 *       历史点不动不重复记账）。</li>
 * </ul>
 * 口径一致性 = 「逐日分段重跑累加的曲线」≡「同区间一次性全区间回测」逐点一致
 * （domain TrackIncrementalConsistencyTest 锁定）。两处声明性偏差：
 * <ol>
 *   <li><b>liquidateAtEnd=false</b>（{@link SimulationOptions} 本仓新增开关）：
 *       跟踪记「发生了什么」（连续持仓），无末日强平逐笔/强平费——与一次性回测
 *       （默认 true，报表口径）在<b>区间末日点</b>差一笔强平费用，interior 点
 *       严格一致；</li>
 *   <li>面板装载复用 {@link BacktestMarketView}（start 前 120 分区指标预热 +
 *       {@code range}（票03 formal_range）排除预热段）——信号在全量面板评估、
 *       模拟域 = 注册区间，TSP formal_range 同语义。</li>
 * </ol>
 *
 * <p>逐日持仓/信号流水：一次全区间重跑的产物反推——净值/信号直接取曲线点与
 * 当日成交腿；历史日持仓按逐笔序列重建（portfolio 路径同标的同时至多一持仓、
 * liquidateAtEnd=false 下全部真实出场都在逐笔中——含受阻挂起未决者，重建精确）。
 */
@Component
public class TrackRunExe {

    private static final Logger log = LoggerFactory.getLogger(TrackRunExe.class);

    private final BacktestMarketView marketView;
    private final TrackRepository repository;
    private final StrategyRegistry strategyRegistry;

    public TrackRunExe(BacktestMarketView marketView, TrackRepository repository,
                       StrategyRegistry strategyRegistry) {
        this.marketView = marketView;
        this.repository = repository;
        this.strategyRegistry = strategyRegistry;
    }

    /**
     * 对单个注册执行一轮增量记账（回调逐注册调用，异常由调用方隔离）。
     *
     * @return 记账日数（0 = 无可记账：面板空/区间未到）
     */
    public int runRegistration(TrackRegistrationRow registration, LocalDate tradeDate) {
        TrackParams params = TrackParams.parseSnapshot(registration.paramsJson(), strategyRegistry,
                registration.strategyRef());
        LocalDate start = effectiveStart(params, registration.createdAt());
        if (start.isAfter(tradeDate)) {
            log.debug("track registration {} start {} after trade date {}, skip",
                    registration.id(), start, tradeDate);
            return 0;
        }
        StrategyBacktestService.PanelData panel =
                marketView.load(params.symbols(), start, tradeDate);
        if (panel.barsBySymbol().isEmpty()) {
            log.warn("track registration {} empty panel for [{}, {}], skip",
                    registration.id(), start, tradeDate);
            return 0;
        }

        // 全区间重跑（模拟域 = [start, tradeDate]，连续持仓口径）
        // liquidateAtEnd=false：跟踪口径不做末日强平（强平费会污染逐日记账）；
        // 关闭路径与票01 默认口径其余行为逐位一致（testfix golden 佐证）
        SimulationOptions options = SimulationOptions.DEFAULT.withLiquidateAtEnd(false);
        SimResult result = StrategyBacktestService.run(
                StrategyBacktestService.StrategyBacktestRequest.builder()
                        .data(panel)
                        .registry(strategyRegistry)
                        .entryStrategies(params.entryStrategies().toArray(new String[0]))
                        .exitStrategies(params.exitStrategies().toArray(new String[0]))
                        .params(params.resolvedParams(strategyRegistry))
                        .range(new Range(start, tradeDate))
                        .matcher(params.matcher())
                        .options(options)
                        .build());

        LocalDate latestRecorded = repository.latestRun(registration.id())
                .map(TrackRepository.DailyRunRow::tradeDate).orElse(null);
        List<SimResult.EquityPoint> curve = result.equityCurve();
        List<LocalDate> bookDates = bookDates(curve, start, tradeDate, latestRecorded);
        if (bookDates.isEmpty()) {
            return 0;
        }

        // 逐笔 + 未平仓入场腿（liquidateAtEnd=false 下区间末仍持有的持仓无逐笔记录
        // ——合成 exit=MAX 的开放腿，使 BUY 记账/历史日持仓重建可见；exit=MAX 永不
        // 落任何记账日的 SELL 腿）
        List<TradeRecord> trades = new ArrayList<>(result.trades());
        for (SimResult.OpenPosition pos : result.openPositions()) {
            trades.add(new TradeRecord(pos.symbol(), pos.name(),
                    LocalDate.parse(pos.entryDate()), LocalDate.MAX, pos.entryPrice(), 0.0,
                    0.0, pos.holdDays(), "open", pos.shares(), pos.shares() / 100.0, 0.0,
                    pos.entryValue(), 0.0, 0.0, 0.0, null, null, 0, null, null));
        }

        // 逐笔按 (日期, BUY 先于 SELL) 归组；持仓重建索引表
        Map<LocalDate, List<TradeRecord>> tradesByDate = groupTradesByDate(trades);
        List<SimResult.OpenPosition> finalPositions = result.openPositions();
        MatcherConfig matcher = params.matcher();
        int booked = 0;
        for (LocalDate date : bookDates) {
            boolean isTradeDate = date.equals(tradeDate);
            String equityJson = equityJson(curve, date, matcher, isTradeDate, finalPositions);
            String positionsJson = positionsJson(isTradeDate
                    ? openPositionsOf(finalPositions)
                    : reconstructPositions(trades, curve, date));
            List<SignalInsert> signals = signalsOf(tradesByDate.getOrDefault(date, List.of()), date);
            repository.saveDailyRun(registration.id(), date, equityJson, positionsJson, signals);
            booked++;
        }
        log.info("track registration {} booked {} day(s) up to {} (latest_recorded={})",
                registration.id(), booked, tradeDate, latestRecorded);
        return booked;
    }

    // ─────────────────────────────────────────────── 内部

    /** 起始日 = 快照 start_date，缺省 = 注册创建日（北京时区，管道交易日同口径）。 */
    static LocalDate effectiveStart(TrackParams params, Instant createdAt) {
        if (params.startDate() != null) {
            return params.startDate();
        }
        return LocalDate.ofInstant(createdAt, MarketSessions.CN_TZ);
    }

    /**
     * 待记账日（升序）：曲线日中 &gt; latestRecorded 的全部（回补/补缺口）+ 当日恒入列
     * （upsert 覆盖语义——重跑不重复、修复覆盖当日点）。曲线空（区间内零信号）→
     * 记 initialCapital 平点（不造持仓/信号，如实空态）。
     */
    private static List<LocalDate> bookDates(List<SimResult.EquityPoint> curve, LocalDate start,
                                             LocalDate tradeDate, LocalDate latestRecorded) {
        List<LocalDate> dates = new ArrayList<>();
        for (SimResult.EquityPoint point : curve) {
            LocalDate date = LocalDate.parse(point.date());
            if (!date.isBefore(start) && !date.isAfter(tradeDate)
                    && (latestRecorded == null || date.isAfter(latestRecorded))) {
                dates.add(date);
            }
        }
        if (dates.isEmpty() && curve.isEmpty()
                && (latestRecorded == null || tradeDate.isAfter(latestRecorded))) {
            dates.add(tradeDate);   // 零信号平点：仅当日（回补逐日平点无信息量，留空态）
        }
        if (latestRecorded != null && !tradeDate.isAfter(latestRecorded)
                && !dates.contains(tradeDate) && !curve.isEmpty()) {
            // 同日重跑：当日点已记账 → 仍入列，走 upsert 覆盖当日点（修复语义）；
            // 历史点不入列（不重复记账）
            dates.add(tradeDate);
        }
        dates.sort(LocalDate::compareTo);
        return dates;
    }

    /** 当日净值 jsonb（引擎 EquityPoint 键原样；曲线空 → initialCapital 平点）。 */
    private static String equityJson(List<SimResult.EquityPoint> curve, LocalDate date,
                                     MatcherConfig matcher,
                                     boolean isTradeDate, List<SimResult.OpenPosition> finals) {
        SimResult.EquityPoint point = null;
        for (SimResult.EquityPoint candidate : curve) {
            if (date.toString().equals(candidate.date())) {
                point = candidate;
                break;
            }
        }
        Map<String, Object> json = new LinkedHashMap<>();
        if (point != null) {
            json.put("value", point.value());
            json.put("cash", point.cash());
            json.put("positions", point.positions());
            json.put("exposure", point.exposure());
        } else {
            // 零信号平点（区间内从未开仓）：净值 = 初始资金，如实空持仓
            double initial = matcher.initialCapital();
            json.put("value", initial);
            json.put("cash", initial);
            json.put("positions", isTradeDate ? finals.size() : 0);
            json.put("exposure", 0.0);
        }
        return Json.write(json);
    }

    /** 持仓 jsonb（OpenPosition 键原样：symbol/name/entry_date/entry_price/shares/entry_value/hold_days）。 */
    private static String positionsJson(List<Map<String, Object>> positions) {
        return Json.write(positions);
    }

    private static List<Map<String, Object>> openPositionsOf(List<SimResult.OpenPosition> finals) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (SimResult.OpenPosition pos : finals) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("symbol", pos.symbol());
            item.put("name", pos.name());
            item.put("entry_date", pos.entryDate());
            item.put("entry_price", pos.entryPrice());
            item.put("shares", pos.shares());
            item.put("entry_value", pos.entryValue());
            item.put("hold_days", pos.holdDays());
            out.add(item);
        }
        return out;
    }

    /**
     * 历史日持仓重建：portfolio 路径同标的同时至多一持仓、liquidateAtEnd=false 下
     * 全部真实出场都进逐笔（含区间末仍持有的开放腿——exit=MAX 哨兵）→
     * 「入场 ≤ D 且（无出场或出场 &gt; D）」即持仓 holdDays = 曲线日索引差
     * （引擎日初自增语义：入场日 0）。
     */
    private static List<Map<String, Object>> reconstructPositions(List<TradeRecord> trades,
                                                                  List<SimResult.EquityPoint> curve,
                                                                  LocalDate date) {
        Map<String, Integer> dayIndex = new HashMap<>();
        for (int i = 0; i < curve.size(); i++) {
            dayIndex.put(curve.get(i).date(), i);
        }
        Map<String, TradeRecord> open = new TreeMap<>();
        for (TradeRecord trade : trades) {
            if (!trade.entryDate().isAfter(date)
                    && trade.exitDate().isAfter(date)) {
                open.put(trade.symbol(), trade);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (TradeRecord trade : open.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("symbol", trade.symbol());
            item.put("name", trade.name());
            item.put("entry_date", trade.entryDate().toString());
            item.put("entry_price", trade.entryPrice());
            item.put("shares", trade.shares());
            item.put("entry_value", trade.entryValue());
            Integer entryIdx = dayIndex.get(trade.entryDate().toString());
            Integer dateIdx = dayIndex.get(date.toString());
            item.put("hold_days", entryIdx != null && dateIdx != null ? dateIdx - entryIdx : 0);
            out.add(item);
        }
        return out;
    }

    /**
     * 当日成交腿 → 信号行（BUY=入场腿 / SELL=出场腿，同日先买后卖）。一笔交易的
     * 两条腿按各自日期归属（入场腿只在 entryDate 记、出场腿只在 exitDate 记；
     * 同日进出两腿同日落）。
     */
    private static List<SignalInsert> signalsOf(List<TradeRecord> trades, LocalDate date) {
        List<SignalInsert> out = new ArrayList<>();
        for (TradeRecord trade : trades) {
            if (!trade.entryDate().equals(date)) {
                continue;
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("name", trade.name());
            detail.put("price", trade.entryPrice());
            detail.put("shares", trade.shares());
            detail.put("value", trade.entryValue());
            detail.put("signal_date", trade.entrySignalDate() == null ? null : trade.entrySignalDate().toString());
            detail.put("score", trade.entryScore());
            out.add(new SignalInsert(trade.symbol(), "BUY", Json.write(detail)));
        }
        for (TradeRecord trade : trades) {
            if (!trade.exitDate().equals(date)) {
                continue;
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("name", trade.name());
            detail.put("price", trade.exitPrice());
            detail.put("shares", trade.shares());
            detail.put("value", trade.exitValue());
            detail.put("signal_date", trade.exitSignalDate() == null ? null : trade.exitSignalDate().toString());
            detail.put("pnl_pct", trade.pnlPct());
            detail.put("pnl_amount", trade.pnlAmount());
            detail.put("reason", trade.exitReason());
            detail.put("duration", trade.duration());
            detail.put("blocked_exit_days", trade.blockedExitDays());
            out.add(new SignalInsert(trade.symbol(), "SELL", Json.write(detail)));
        }
        return out;
    }

    private static Map<LocalDate, List<TradeRecord>> groupTradesByDate(List<TradeRecord> trades) {
        Map<LocalDate, List<TradeRecord>> byDate = new TreeMap<>();
        for (TradeRecord trade : trades) {
            if (trade.entryDate().equals(trade.exitDate())) {
                byDate.computeIfAbsent(trade.entryDate(), k -> new ArrayList<>()).add(trade);
                continue;   // 同日进出（close_t 口径可能）：同日 BUY+SELL 两组
            }
            byDate.computeIfAbsent(trade.entryDate(), k -> new ArrayList<>()).add(trade);
            byDate.computeIfAbsent(trade.exitDate(), k -> new ArrayList<>()).add(trade);
        }
        return byDate;
    }

    /** 小序列化面（BizException 归一 IO 失败——快照损坏路径已在 parse 收口）。 */
    private static final class Json {

        private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
                new com.fasterxml.jackson.databind.ObjectMapper();

        static String write(Map<String, Object> value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (Exception e) {
                throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                        "记账 jsonb 序列化失败: " + e.getMessage());
            }
        }

        static String write(List<Map<String, Object>> value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (Exception e) {
                throw new BizException(TrackErrors.SNAPSHOT_FIELD_INVALID,
                        "持仓 jsonb 序列化失败: " + e.getMessage());
            }
        }
    }
}
