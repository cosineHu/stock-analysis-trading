package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.market.MinuteKlineRow;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;

/**
 * 回测引擎 — 撮合模拟 + 统计计算（移植 TSP engine.py 的两条 matrix-native 生产路径）。
 *
 * <p>只移植生产路径：<b>independent</b>（mode=full，
 * {@code simulate_independent_market_matrix}——每个买入信号独立执行、不受资金约束，
 * 100 股样本腿）与 <b>portfolio</b>（mode=position，{@code simulate_market_matrix}——
 * 账户级槽位/敞口/现金三重闸）。TSP 的 panel 版四方法与 legacy 双路径生产零调用，
 * 不移植；legacy 统计口径（_calc_stats）保留为公共工具并锁定单元证据。
 *
 * <p>逐日固定顺序（portfolio）：持仓天数推进 → 风控退出（止损/移动止损/移动止盈：
 * open 穿线按 open 成交、盘中穿线按线价成交；固定止盈 open/高点触线成交）→
 * 计划出场（pending_exit 挂单续卖 &gt; 卖点信号 &gt; max_hold 到期 &gt; 末日 end）→
 * 买入（score 降序、槽位/敞口/现金三重闸、等权或 score_weight、100 股整手 floor）。
 *
 * <p>T+1 成交口径（CONTEXT.md，TSP 逐字镜像）：open_t+1 由矩阵构建期信号右移表达；
 * 当日卖出禁当日回买（sold_today）；卖出受阻（一字跌停/停牌/无有效价）挂
 * pending_exit 次日续卖；close_t 收盘封板/一字涨停禁买、一字跌停禁卖（锁标志 +
 * OHLC 四价一致，容差 max(|close|×1e-4, 0.01 元)）；期末对递延持仓强制按末日价格
 * 落账（force 跳过可卖性闸门）；Sharpe 用样本标准差（ddof=1）；停牌（tradable=false）
 * 拒单。
 * 无显式「当日买不可当日卖」检查——由成交口径表达（TSP 语义）。
 *
 * <p>分钟级精确成交（TSP minute_fill / {@code exit_fill=signal_next_minute}）：
 * {@code MinuteFillLoader} 注入触发日的分钟K（app 层实现，引擎只消费内存行）——
 * 有参考线（ma 剔除当根）按分钟穿越成交（开盘已越线按开盘、盘中触线按线价、
 * 未穿越按收盘），无参考线按 VWAP（Σamount/(Σvolume×100)，#387），无分钟数据
 * 诚实退日K价；{@code SIGNAL_NEXT_MINUTE} 出场仅 signal 理由生效，分钟收盘向下
 * 穿越触发线 → 下一分钟开盘成交，未穿越/无下一分钟 → pending_exit + 次日开盘
 * 续卖（pending_exit_next_open）。entry_price 逐格覆盖（分钟策略专用）仍不移植。
 *
 * <p>纯 Java、无 Spring/IO 依赖：输入内存矩阵 + 配置，输出结果对象。
 */
public final class BacktestEngine {

    /** 蒙卡默认模拟次数与固定种子（TSP _mc_drawdown_percentiles 硬编码口径）。 */
    public static final int MONTE_CARLO_SIMS = 1000;
    public static final long MONTE_CARLO_SEED = 42L;
    /** 内存护栏：samples/equity/peak/dd 合计 ≤ 2M 单元（~64MB 峰值）。 */
    static final int MONTE_CARLO_CELL_BUDGET = 2_000_000;
    private static final double SQRT_252 = Math.sqrt(252.0);

    /** 进度回调（portfolio 约 20 交易日 / independent 约 500 候选一报，SSE 编排层消费）。 */
    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(int day, int total, String date, double equity);
    }

    /**
     * 分钟K注入缝（minute_fill 数据面）：按 (symbol, date) 取当日分钟K
     * （时间升序），无数据返回 null/空表——引擎按缓存缺失诚实退日K口径。
     * app 层实现须自备 per-date 分区缓存（引擎会对触发 (symbol,date) 对高频调用）。
     */
    @FunctionalInterface
    public interface MinuteFillLoader {
        List<MinuteKlineRow> load(String symbol, LocalDate date);
    }

    public BacktestEngine() {
    }

    // ── independent 路径（mode=full） ──────────────────────────────────

    /** {@code simulate_independent_market_matrix}：预构建矩阵上的全候选独立执行。 */
    public SimResult simulateIndependentMarketMatrix(MarketMatrix matrix, int rawCandidates,
                                                     MatcherConfig config, SimulationOptions options) {
        return simulateIndependentMarketMatrix(matrix, rawCandidates, config, options, null, null);
    }

    public SimResult simulateIndependentMarketMatrix(
            MarketMatrix matrix, int rawCandidates, MatcherConfig config, SimulationOptions options,
            ProgressListener progress, BooleanSupplier cancel) {
        return simulateIndependentMarketMatrix(matrix, rawCandidates, config, options,
                progress, cancel, null);
    }

    public SimResult simulateIndependentMarketMatrix(
            MarketMatrix matrix, int rawCandidates, MatcherConfig config, SimulationOptions options,
            ProgressListener progress, BooleanSupplier cancel, MinuteFillLoader minuteLoader) {
        options = options == null ? SimulationOptions.DEFAULT : options;
        double buyCostPct = config.buyCostPct();
        double sellCostPct = config.sellCostPct();
        List<TradeRecord> trades = new ArrayList<>();
        Map<String, Long> execution = independentExecutionStats(
                Math.max((long) rawCandidates - matrix.entryCount(), 0L));
        Map<String, Map<LocalDate, List<MinuteKlineRow>>>
                minuteCache = loadMinuteFillCache(matrix, config, minuteLoader);

        // 候选顺序：np.nonzero(行主) 后按 (asset, time) 字典序（np.lexsort）
        List<int[]> candidates = new ArrayList<>();
        for (int t = 0; t < matrix.timeCount(); t++) {
            for (int a = 0; a < matrix.assetCount(); a++) {
                if (matrix.entry(t, a)) {
                    candidates.add(new int[] {a, t});
                }
            }
        }
        candidates.sort((x, y) -> x[0] != y[0] ? Integer.compare(x[0], y[0])
                : Integer.compare(x[1], y[1]));

        int seq = 0;
        for (int[] candidate : candidates) {
            seq++;
            if (cancel != null && cancel.getAsBoolean()) {
                break;
            }
            if (progress != null && (seq == 1 || seq % 500 == 0)) {
                progress.onProgress(seq, candidates.size(), matrix.timestampLabel(candidate[1]), 0.0);
            }
            int timeId = candidate[1];
            int assetId = candidate[0];
            String blocked = canBuy(matrix, config, timeId, assetId);
            if (blocked != null) {
                execution.merge(blocked, 1L, Long::sum);
                continue;
            }
            double score = entryScore(matrix, timeId, assetId);
            if (config.scoreMin() != null && score < config.scoreMin()) {
                execution.merge("buy_score_filter", 1L, Long::sum);
                continue;
            }
            if (config.scoreMax() != null && score > config.scoreMax()) {
                execution.merge("buy_score_filter", 1L, Long::sum);
                continue;
            }
            List<Integer> futureTimes = new ArrayList<>();
            for (int future = timeId + 1; future < matrix.timeCount(); future++) {
                if (matrix.present(future, assetId)) {
                    futureTimes.add(future);
                }
            }
            if (futureTimes.isEmpty()) {
                execution.merge("sell_no_future", 1L, Long::sum);
                continue;
            }
            double entryPrice = refill(matrix, config, minuteCache, timeId, assetId, "buy",
                    entryPrice(matrix, config, timeId, assetId));
            String entryDate = matrix.timestampLabel(timeId);
            double highAtEntry = matrix.high(timeId, assetId);
            IndependentPosition pos = new IndependentPosition();
            pos.entryTime = timeId;
            pos.entryDate = entryDate;
            pos.entrySignalDate = signalDate(matrix.entrySignalTime(timeId, assetId), entryDate, matrix);
            pos.entrySignalId = matrix.entrySignalId(matrix.entrySignalCode(timeId, assetId));
            pos.entryPrice = entryPrice;
            pos.entryScore = score;
            pos.holdDays = 0;
            // close_t 收盘成交：当日 high 发生在建仓之前，不得进入移动止损峰值
            // （峰值虚高会把风控线整体上移、退出提前——时间口径错误）；open 成交
            // 与 minute_fill 盘中细化成交（_intraday_entry：建仓后冲高合法）仍计入
            //（Python max(entry_price, high)：high 为 NaN 时比较为假、取 entry_price）。
            pos.maxHigh = config.entryFill() == MatcherConfig.FillPolicy.CLOSE_T
                    && !intradayEntry(config, minuteCache)
                    ? entryPrice
                    : (Double.isFinite(highAtEntry) && highAtEntry > entryPrice
                            ? highAtEntry : entryPrice);
            pos.pendingExitReason = null;
            pos.pendingExitSignalDate = null;
            pos.pendingExitSignalId = null;
            pos.blockedExitDays = 0;

            boolean closed = false;
            for (int futurePos = 0; futurePos < futureTimes.size(); futurePos++) {
                int future = futureTimes.get(futurePos);
                pos.holdDays++;
                String dateText = matrix.timestampLabel(future);
                RiskExit risk = riskExit(matrix, config, pos.entryTime, pos.entryPrice, pos.maxHigh,
                        pos.pendingExitReason != null, future, assetId);
                if (risk != null && tryCloseIndependent(matrix, config, minuteCache, pos, future,
                        assetId, risk.reason(), risk.override(), dateText, trades, execution,
                        buyCostPct, sellCostPct, false)) {
                    closed = true;
                    break;
                }
                String reason = null;
                String exitSignalDate = dateText;
                if (pos.pendingExitReason != null) {
                    reason = pos.pendingExitReason;
                    exitSignalDate = pos.pendingExitSignalDate != null
                            ? pos.pendingExitSignalDate : dateText;
                } else if (matrix.exit(future, assetId)) {
                    reason = ExitReasons.SIGNAL;
                    exitSignalDate = signalDate(matrix.exitSignalTime(future, assetId), dateText, matrix);
                } else if (config.maxHoldDays() != null && pos.holdDays >= config.maxHoldDays()) {
                    reason = ExitReasons.MAX_HOLD;
                } else if (futurePos == futureTimes.size() - 1) {
                    reason = ExitReasons.END;
                }
                if (reason != null && tryCloseIndependent(matrix, config, minuteCache, pos,
                        future, assetId, reason, null, exitSignalDate, trades, execution,
                        buyCostPct, sellCostPct, false)) {
                    closed = true;
                    break;
                }
                double highPrice = matrix.high(future, assetId);
                if (Double.isFinite(highPrice) && highPrice > pos.maxHigh) {
                    pos.maxHigh = highPrice;
                }
            }
            // 尾部仍被递延（封板/停牌）的持仓不再静默丢弃：期末已无未来数据可等，
            // 按末日价格强制记录平仓（force 跳过可卖性闸门），blocked_exit_days>0
            // 保留「曾受阻」；未受阻则按末日 end 平仓（TSP 同款防御分支）
            if (!closed && !futureTimes.isEmpty()) {
                int lastTime = futureTimes.get(futureTimes.size() - 1);
                tryCloseIndependent(matrix, config, minuteCache, pos, lastTime, assetId,
                        pos.pendingExitReason != null ? pos.pendingExitReason : ExitReasons.END, null,
                        matrix.timestampLabel(lastTime), trades, execution, buyCostPct,
                        sellCostPct, true);
            }
        }

        return calcIndependentCandidateResult(trades, rawCandidates, execution, matrix, options);
    }

    /** _try_close（independent）：分钟触发（signal_next_minute，仅 signal 理由）→
     * 分钟收盘穿越后下一分钟开盘成交，未穿越挂 pending + 次日开盘续卖；
     * 其余出场经 _refill 细化。force=true 期末强制落账——已无未来数据可等，
     * 跳过可卖性闸门按末日价格记录（force 分支不做分钟触发）。 */
    private boolean tryCloseIndependent(MarketMatrix matrix, MatcherConfig config,
                                        Map<String, Map<LocalDate, List<MinuteKlineRow>>> minuteCache,
                                        IndependentPosition pos, int timeId, int assetId,
                                        String reason, Double overridePrice, String signalDate,
                                        List<TradeRecord> trades, Map<String, Long> execution,
                                        double buyCostPct, double sellCostPct, boolean force) {
        String signalId = ExitReasons.SIGNAL.equals(reason)
                ? matrix.exitSignalId(matrix.exitSignalCode(timeId, assetId)) : null;
        boolean minuteTrigger = config.exitFill() == MatcherConfig.FillPolicy.SIGNAL_NEXT_MINUTE
                && ExitReasons.SIGNAL.equals(reason);
        if (!force && minuteTrigger && overridePrice == null) {
            if (pos.pendingExitNextOpen) {
                // 次日开盘续卖（上游不验价，交由 _can_sell 拦无效价）
                double openPrice = matrix.open(timeId, assetId);
                overridePrice = validPrice(openPrice) ? openPrice : null;
            } else {
                Double trigger = minuteTriggerPrice(matrix, config, minuteCache, timeId, assetId);
                if (trigger == null) {
                    if (pos.pendingExitReason == null) {
                        pos.pendingExitReason = reason;
                        pos.pendingExitSignalDate = signalDate;
                        pos.pendingExitSignalId = signalId;
                        execution.merge("pending_exit", 1L, Long::sum);
                    }
                    pos.pendingExitNextOpen = true;
                    pos.blockedExitDays++;
                    execution.merge("sell_minute_trigger_fallback", 1L, Long::sum);
                    return false;
                }
                overridePrice = trigger;
            }
        }
        String blocked = force ? null : canSell(matrix, config, timeId, assetId, overridePrice);
        if (blocked != null) {
            if (pos.pendingExitReason == null) {
                pos.pendingExitReason = reason;
                pos.pendingExitSignalDate = signalDate;
                pos.pendingExitSignalId = signalId;
                execution.merge("pending_exit", 1L, Long::sum);
            }
            if (minuteTrigger) {
                pos.pendingExitNextOpen = true;
            }
            pos.blockedExitDays++;
            execution.merge(blocked, 1L, Long::sum);
            return false;
        }
        double exitPrice = overridePrice != null ? overridePrice
                : refill(matrix, config, minuteCache, timeId, assetId, "sell",
                        exitPrice(matrix, config, timeId, assetId));
        double shares = 100.0;
        // M151（补 M150 尾，上游 _simulate_independent_matrix._try_close 同式）：
        // hfq 面板价 ×total，逐笔价/额回交易所口径——入场金额按入场 cum 折算，
        // 出场金额按 shares/入场 cum × 面板出场价（份额留缩放空间，比率即复权
        // 记账口径，与 portfolio 路径同语义）；qfq scale 恒 1.0 逐位不变。
        double entryScale = matrix.scaleAt(pos.entryTime, assetId);
        double entryValue = shares * (pos.entryPrice / entryScale) * (1 + buyCostPct);
        double exitValue = (shares / entryScale) * exitPrice * (1 - sellCostPct);
        double pnlAmount = exitValue - entryValue;
        double pnlPct = entryValue > 0 ? pnlAmount / entryValue : 0.0;
        double entryPriceOut = pos.entryPrice / entryScale;
        double exitPriceOut = exitPrice / matrix.scaleAt(timeId, assetId);
        trades.add(new TradeRecord(
                matrix.symbol(assetId), matrix.name(assetId),
                LocalDate.parse(pos.entryDate), LocalDate.parse(matrix.timestampLabel(timeId)),
                NumericCompat.pyRound(entryPriceOut, 4), NumericCompat.pyRound(exitPriceOut, 4),
                NumericCompat.pyRound(pnlPct, 6), pos.holdDays, reason,
                shares, 1.0, 0.0,
                NumericCompat.pyRound(entryValue, 2), NumericCompat.pyRound(exitValue, 2),
                NumericCompat.pyRound(pnlAmount, 2), NumericCompat.pyRound(pos.entryScore, 2),
                LocalDate.parse(pos.entrySignalDate), LocalDate.parse(signalDate),
                pos.blockedExitDays, pos.entrySignalId,
                ExitReasons.SIGNAL.equals(reason)
                        ? (pos.pendingExitSignalId != null ? pos.pendingExitSignalId : signalId)
                        : null));
        return true;
    }

    /** _calc_independent_candidate_result：按候选执行样本聚合（mode=full）。 */
    private SimResult calcIndependentCandidateResult(List<TradeRecord> trades, long nCandidates,
                                                     Map<String, Long> execution, MarketMatrix matrix,
                                                     SimulationOptions options) {
        List<Integer> shape = List.of(matrix.timeCount(), matrix.assetCount());
        if (trades.isEmpty()) {
            SimStats stats = SimStats.builder()
                    .mode("full").fullKind("candidate_execution")
                    .error("no executable trades")
                    .nCandidates(nCandidates).nTrades(0L)
                    .execution(execution)
                    .marketMatrixShape(shape)
                    .build();
            return new SimResult(List.of(), List.of(), List.of(), List.of(), stats);
        }
        double[] pnls = new double[trades.size()];
        double[] durations = new double[trades.size()];
        for (int i = 0; i < trades.size(); i++) {
            pnls[i] = trades.get(i).pnlPct();
            durations[i] = trades.get(i).duration();
        }
        double avgWin = meanAbove(pnls, 0.0);
        double avgLoss = Math.abs(meanBelowOrEqual(pnls, 0.0));

        // 按退出日聚合已实现样本收益，构造「样本收益曲线」（非账户净值）
        Map<String, List<Double>> dailyReturns = new TreeMap<>();
        for (TradeRecord trade : trades) {
            dailyReturns.computeIfAbsent(trade.exitDate().toString(), k -> new ArrayList<>())
                    .add(trade.pnlPct());
        }
        List<SimResult.EquityPoint> equityCurve = new ArrayList<>();
        List<SimResult.DatedValue> drawdownCurve = new ArrayList<>();
        List<Double> equityValues = new ArrayList<>();
        double equity = 1.0;
        double peak = 1.0;
        double[] dailyAvg = new double[dailyReturns.size()];
        int dayIdx = 0;
        for (Map.Entry<String, List<Double>> entry : dailyReturns.entrySet()) {
            double[] values = toArray(entry.getValue());
            double avgRet = NumericCompat.mean(values);
            dailyAvg[dayIdx++] = avgRet;
            equity *= (1 + avgRet);
            peak = Math.max(peak, equity);
            double dd = peak > 0 ? (equity - peak) / peak : 0.0;
            double equityValue = NumericCompat.pyRound(equity, 4);
            equityValues.add(equityValue);
            // 曲线无条件收集（M16-P1 细分诊断需要日期化净值）——对外暴露仍由
            // SimResult 构造处的 includeCurves 门控，payload 形状不变
            equityCurve.add(new SimResult.EquityPoint(entry.getKey(), equityValue, null,
                    values.length, null));
            drawdownCurve.add(new SimResult.DatedValue(entry.getKey(),
                    NumericCompat.pyRound(dd, 4)));
        }

        double[] values = toArray(equityValues);
        double totalReturn = values.length > 0 ? values[values.length - 1] - 1.0 : 0.0;
        double runningPeak = values.length > 0 ? values[0] : 0.0;
        double maxDrawdown = 0.0;
        for (double v : values) {
            runningPeak = Math.max(runningPeak, v);
            maxDrawdown = Math.min(maxDrawdown, v / runningPeak - 1);
        }
        // 样本标准差（ddof=1）：与主流回测库惯例一致（TSP L3460 同口径）；
        // 单样本 std=nan → 守卫为 0
        double std = NumericCompat.stdSample(dailyAvg);
        double sharpe = dailyAvg.length > 1 && std > 0
                ? NumericCompat.mean(dailyAvg) / std * SQRT_252 : 0.0;
        Double sortino = sortinoRatio(dailyAvg);
        double[] block = perTradeBlock(pnls, durations);
        Double mcP50 = null;
        Double mcP95 = null;
        if (options.includeMonteCarlo()) {
            double[] mc = mcDrawdownPercentiles(pnls, MONTE_CARLO_SIMS);
            mcP50 = nanToNull(mc[0]);
            mcP95 = nanToNull(mc[1]);
        }
        SimStats.Builder builder = SimStats.builder()
                .mode("full").fullKind("candidate_execution")
                .nCandidates(nCandidates)
                .nTrades((long) trades.size())
                .nDays((long) dailyReturns.size())
                .avgDailyCandidates(NumericCompat.pyRound(
                        (double) trades.size() / Math.max(dailyReturns.size(), 1), 1))
                .avgReturn(NumericCompat.pyRound(NumericCompat.mean(pnls), 4))
                .medianReturn(NumericCompat.pyRound(NumericCompat.median(pnls), 4))
                .winRate(NumericCompat.pyRound(countAbove(pnls, 0.0) / (double) pnls.length, 4))
                .profitFactor(avgLoss > 0 ? NumericCompat.pyRound(avgWin / avgLoss, 2) : null)
                .best(block[0]).worst(block[1])
                .avgDuration(NumericCompat.pyRound(NumericCompat.mean(durations), 1))
                .totalReturn(NumericCompat.pyRound(totalReturn, 4))
                .maxDrawdown(NumericCompat.pyRound(maxDrawdown, 4))
                .sharpe(NumericCompat.pyRound(sharpe, 2))
                .sortino(sortino == null ? null : NumericCompat.pyRound(sortino, 2))
                .execution(execution)
                .marketMatrixShape(shape);
        if (options.includeReturnDistribution()) {
            builder.returnDistribution(returnDistribution(pnls));
        }
        builder.mcMaxdd(mcP50, mcP95);
        // M16-P1 交易细分诊断：trades/曲线已就绪，装配层追加（零撮合改动）
        builder.exitReasonStats(StatsDiagnostics.exitReasonStats(trades))
                .maxConsecutiveLoss(StatsDiagnostics.maxConsecutiveLoss(trades))
                .periodReturns(StatsDiagnostics.periodReturns(equityCurve))
                .drawdownSegments(StatsDiagnostics.drawdownSegments(equityCurve));
        SimStats stats = builder.build();
        return new SimResult(
                options.includeCurves() ? equityCurve : List.of(),
                options.includeCurves() ? drawdownCurve : List.of(),
                options.includeTrades() ? trades : List.of(),
                options.includePerSymbolStats() ? calcPerSymbol(trades) : List.of(),
                stats);
    }

    // ── portfolio 路径（mode=position） ────────────────────────────────

    /** {@code simulate_market_matrix}：预构建矩阵上的账户级撮合（入口无信号 → 空结果）。 */
    public SimResult simulateMarketMatrix(MarketMatrix matrix, MatcherConfig config,
                                          SimulationOptions options) {
        return simulateMarketMatrix(matrix, config, options, null, null);
    }

    public SimResult simulateMarketMatrix(MarketMatrix matrix, MatcherConfig config,
                                          SimulationOptions options, ProgressListener progress,
                                          BooleanSupplier cancel) {
        return simulateMarketMatrix(matrix, config, options, progress, cancel, null);
    }

    public SimResult simulateMarketMatrix(MarketMatrix matrix, MatcherConfig config,
                                          SimulationOptions options, ProgressListener progress,
                                          BooleanSupplier cancel, MinuteFillLoader minuteLoader) {
        options = options == null ? SimulationOptions.DEFAULT : options;
        if (!matrix.hasAnyEntry()) {
            return emptyResult();
        }
        Map<String, Map<LocalDate, List<MinuteKlineRow>>>
                minuteCache = loadMinuteFillCache(matrix, config, minuteLoader);
        PortfolioRun run = new PortfolioRun(matrix, config, options, minuteCache);
        int timeCount = matrix.timeCount();
        for (int timeId = 0; timeId < timeCount; timeId++) {
            String dateText = matrix.timestampLabel(timeId);
            if (timeId % 20 == 0) {
                if (cancel != null && cancel.getAsBoolean()) {
                    break;
                }
                if (progress != null) {
                    progress.onProgress(timeId + 1, timeCount, dateText,
                            NumericCompat.pyRound(run.cash + run.marketValue(), 2));
                }
            }

            Set<Integer> soldToday = new LinkedHashSet<>();
            for (Position pos : run.positions.values()) {
                pos.holdDays++;
            }

            // 风控退出（保护性离场，最高优先级；当日新建仓与 pending 持仓不受风控）
            for (Integer assetId : new ArrayList<>(run.positions.keySet())) {
                Position pos = run.positions.get(assetId);
                if (pos == null || pos.pendingExitReason != null || pos.entryDate.equals(dateText)) {
                    continue;
                }
                if (!matrix.tradable(timeId, assetId) || pos.entryPrice <= 0) {
                    continue;
                }
                RiskExit risk = riskExit(matrix, config, -1, pos.entryPrice, pos.maxHigh, false,
                        timeId, assetId);
                if (risk != null) {
                    run.trySell(timeId, assetId, risk.reason(), dateText, soldToday, risk.override());
                    continue;
                }
                if (config.takeProfitPct() != null) {
                    double takeProfit = pos.entryPrice * (1 + Math.abs(config.takeProfitPct()));
                    double openPrice = matrix.open(timeId, assetId);
                    double highPrice = matrix.high(timeId, assetId);
                    if (Double.isFinite(openPrice) && openPrice >= takeProfit) {
                        run.trySell(timeId, assetId, ExitReasons.TAKE_PROFIT, dateText, soldToday, openPrice);
                    } else if (Double.isFinite(highPrice) && highPrice >= takeProfit) {
                        run.trySell(timeId, assetId, ExitReasons.TAKE_PROFIT, dateText, soldToday, takeProfit);
                    }
                }
            }

            // 计划出场：pending_exit 续卖 > 卖点信号 > max_hold 到期 > 末日 end
            for (Integer assetId : new ArrayList<>(run.positions.keySet())) {
                Position pos = run.positions.get(assetId);
                if (pos == null) {
                    continue;
                }
                String reason = "";
                String signalDate = dateText;
                if (pos.pendingExitReason != null) {
                    reason = pos.pendingExitReason;
                    signalDate = pos.pendingExitSignalDate != null
                            ? pos.pendingExitSignalDate : dateText;
                } else if (matrix.exit(timeId, assetId)) {
                    reason = ExitReasons.SIGNAL;
                    signalDate = signalDate(matrix.exitSignalTime(timeId, assetId), dateText, matrix);
                } else if (config.maxHoldDays() != null && pos.holdDays >= config.maxHoldDays()) {
                    reason = ExitReasons.MAX_HOLD;
                } else if (timeId == timeCount - 1 && options.liquidateAtEnd()) {
                    // 末日强平（TSP 报表口径）：liquidateAtEnd=false（注册跟踪增量
                    // 口径，票09）时末日按连续持仓 interior 日处理，未平仓走
                    // SimResult.openPositions（不产生 end 强平逐笔与强平费用）
                    reason = ExitReasons.END;
                }
                if (!reason.isEmpty()) {
                    run.trySell(timeId, assetId, reason, signalDate, soldToday, null);
                }
            }

            run.processEntries(timeId, soldToday);

            // 峰值价推进（含当日新建仓）+ 最新收盘缓存：close_t 且收盘价成交的当日
            // 建仓不进峰值（当日 high 在建仓之前——峰值虚高会把风控线整体上移）；
            // minute_fill 盘中细化成交与 open 成交仍计入（TSP 同款条件）
            for (Map.Entry<Integer, Position> entry : run.positions.entrySet()) {
                double highPrice = matrix.high(timeId, entry.getKey());
                boolean closeTEntryToday = config.entryFill() == MatcherConfig.FillPolicy.CLOSE_T
                        && !run.intradayEntry(timeId, entry.getKey())
                        && entry.getValue().entryDate.equals(dateText);
                if (Double.isFinite(highPrice) && !closeTEntryToday
                        && highPrice > entry.getValue().maxHigh) {
                    entry.getValue().maxHigh = highPrice;
                }
            }
            for (int assetId = 0; assetId < matrix.assetCount(); assetId++) {
                double close = matrix.close(timeId, assetId);
                if (Double.isFinite(close) && close > 0) {
                    run.lastClose[assetId] = close;
                }
            }

            double marketValue = run.marketValue();
            double equity = run.cash + marketValue;
            double peak = Math.max(run.peak, equity);
            run.peak = peak;
            double drawdown = peak > 0 ? (equity - peak) / peak : 0.0;
            double exposure = equity > 0 ? marketValue / equity : 0.0;
            double equityValue = NumericCompat.pyRound(equity, 2);
            double exposureValue = NumericCompat.pyRound(exposure, 4);
            run.equityValues.add(equityValue);
            run.exposureValues.add(exposureValue);
            // 曲线无条件收集（M16-P1 细分诊断需要日期化净值）——对外暴露仍由
            // SimResult 构造处的 includeCurves 门控，payload 形状不变
            run.equityCurve.add(new SimResult.EquityPoint(dateText, equityValue,
                    NumericCompat.pyRound(run.cash, 2), run.positions.size(), exposureValue));
            run.drawdownCurve.add(new SimResult.DatedValue(dateText,
                    NumericCompat.pyRound(drawdown, 4)));
        }

        SimStats stats = run.calcStats();
        List<SimResult.OpenPosition> openPositions = new ArrayList<>();
        for (Map.Entry<Integer, Position> entry : run.positions.entrySet()) {
            Position pos = entry.getValue();
            openPositions.add(new SimResult.OpenPosition(
                    matrix.symbol(entry.getKey()), matrix.name(entry.getKey()),
                    pos.entryDate, NumericCompat.pyRound(pos.entryPrice, 4),
                    NumericCompat.pyRound(pos.shares, 4),
                    NumericCompat.pyRound(pos.entryValue, 2), pos.holdDays));
        }
        return new SimResult(
                options.includeCurves() ? run.equityCurve : List.of(),
                options.includeCurves() ? run.drawdownCurve : List.of(),
                options.includeTrades() ? run.trades : List.of(),
                options.includePerSymbolStats() ? calcPerSymbol(run.trades) : List.of(),
                stats, List.copyOf(openPositions));
    }

    /** 账户级撮合运行态（TSP 闭包 cash/positions/trades/execution 的 Java 形态）。 */
    private final class PortfolioRun {
        private final MarketMatrix matrix;
        private final MatcherConfig config;
        private final SimulationOptions options;
        private final double buyCostPct;
        private final double sellCostPct;
        private final int maxPositions;
        private final double maxExposurePct;
        private final Map<String, Map<LocalDate, List<MinuteKlineRow>>>
                minuteCache;
        private double cash;
        private double peak;
        private final Map<Integer, Position> positions = new LinkedHashMap<>();
        private final double[] lastClose;
        private final List<TradeRecord> trades = new ArrayList<>();
        private final List<SimResult.EquityPoint> equityCurve = new ArrayList<>();
        private final List<SimResult.DatedValue> drawdownCurve = new ArrayList<>();
        private final List<Double> equityValues = new ArrayList<>();
        private final List<Double> exposureValues = new ArrayList<>();
        private final Map<String, Long> execution = portfolioExecutionStats();

        private PortfolioRun(MarketMatrix matrix, MatcherConfig config, SimulationOptions options,
                             Map<String, Map<LocalDate, List<MinuteKlineRow>>> minuteCache) {
            this.matrix = matrix;
            this.config = config;
            this.options = options;
            this.minuteCache = minuteCache;
            this.buyCostPct = config.buyCostPct();
            this.sellCostPct = config.sellCostPct();
            this.maxPositions = Math.max(config.maxPositions(), 0);
            this.maxExposurePct = Math.min(Math.max(config.maxExposurePct(), 0.0), 1.0);
            this.cash = config.initialCapital();
            this.peak = config.initialCapital();
            this.lastClose = new double[matrix.assetCount()];
            Arrays.fill(lastClose, Double.NaN);
        }

        /** _refill_price：minute_fill 细化（穿越参考线/VWAP），无分钟数据退日K价。 */
        private double refillPrice(int timeId, int assetId, String side, double dailyPrice) {
            return refill(matrix, config, minuteCache, timeId, assetId, side, dailyPrice);
        }

        /** _minute_trigger_price：分钟收盘向下穿越触发线 → 下一分钟开盘价。 */
        private Double minuteTriggerPrice(int timeId, int assetId) {
            return BacktestEngine.minuteTriggerPrice(matrix, config, minuteCache, timeId, assetId);
        }

        /** _intraday_entry：minute_fill 且有分钟数据 → 建仓视为盘中成交。 */
        private boolean intradayEntry(int timeId, int assetId) {
            return config.minuteFill() && !minuteCache.isEmpty();
        }

        /** 策略化仓位单日结果：候选权重（已归一化）+ 预算缩放。 */
    private record PolicyOutcome(double[] weights, double scale) {
    }

    /**
     * _apply_position_policy（M152，上游同名函数同式——矩阵/legacy 两路径共用的
     * 单点）：组装 ctx（最近 50 笔已平仓快照、回撤 = (equity−peak)/peak、60 日
     * 收益窗、策略参数）→ compute → normalize_result 强校验。fail-closed 兜底：
     * compute 抛错或输出非法时当日回退等权、scale=1，并计入 execution
     * {@code position_policy_fallback} 供结果统计暴露——不中断整个回测。
     */
    private PolicyOutcome applyPositionPolicy(MatcherConfig config, List<double[]> selected,
                                              Map<String, List<Double>> recentReturns,
                                              List<TradeRecord> trades, double cash,
                                              double equity, double peak, int openPositions,
                                              Map<String, Long> execution) {
        int n = selected.size();
        double[] fallback = new double[n];
        Arrays.fill(fallback, 1.0 / n);
        PositionPolicyContract.ComputeFn compute = config.positionPolicyCompute();
        if (n == 0 || compute == null) {
            return new PolicyOutcome(fallback, 1.0);
        }
        try {
            int from = Math.max(0, trades.size() - PositionPolicyContract.MAX_CLOSED_TRADES);
            List<PositionPolicyContract.TradeSnapshot> snapshots = new ArrayList<>();
            for (TradeRecord trade : trades.subList(from, trades.size())) {
                snapshots.add(new PositionPolicyContract.TradeSnapshot(trade.symbol(),
                        trade.pnlPct(), trade.duration(), trade.exitReason()));
            }
            double drawdown = peak > 0 ? (equity - peak) / peak : 0.0;
            List<PositionPolicyContract.Candidate> candidates = new ArrayList<>(n);
            for (double[] item : selected) {
                candidates.add(new PositionPolicyContract.Candidate(
                        matrix.symbol((int) item[0]), item[1]));
            }
            PositionPolicyContract.PositionSizingContext ctx =
                    new PositionPolicyContract.PositionSizingContext(candidates, recentReturns,
                            snapshots,
                            new PositionPolicyContract.PortfolioState(cash, equity, drawdown,
                                    openPositions),
                            config.positionPolicyParams() == null
                                    ? Map.of() : config.positionPolicyParams());
            PositionPolicyContract.Normalized normalized =
                    PositionPolicyContract.normalizeResult(compute.compute(ctx), n);
            return new PolicyOutcome(normalized.weights(), normalized.budgetScale());
        } catch (Exception e) {
            execution.merge("position_policy_fallback", 1L, Long::sum);
            return new PolicyOutcome(fallback, 1.0);
        }
    }

    /** _mark_pending：首阻记 pending + blocked 递增；next_open 置次日开盘续卖。 */
        private void markPending(int assetId, String reason, String signalDate,
                                 String signalId, boolean nextOpen) {
            Position pos = positions.get(assetId);
            if (pos.pendingExitReason == null) {
                pos.pendingExitReason = reason;
                pos.pendingExitSignalDate = signalDate;
                pos.pendingExitSignalId = signalId;
                execution.merge("pending_exit", 1L, Long::sum);
            }
            if (nextOpen) {
                pos.pendingExitNextOpen = true;
            }
            pos.blockedExitDays++;
        }

        /** _market_value：最新收盘估值，缺价回落成本价（按仓位开立顺序累加）。 */
        private double marketValue() {
            double total = 0.0;
            for (Map.Entry<Integer, Position> entry : positions.entrySet()) {
                double mark = lastClose[entry.getKey()];
                if (!validPrice(mark)) {
                    mark = entry.getValue().entryPrice;
                }
                total += entry.getValue().shares * mark;
            }
            return total;
        }

        /** _process_entries：score 降序 + 槽位/敞口/现金三重闸 + 100 股整手 floor。 */
        private void processEntries(int timeId, Set<Integer> soldToday) {
            // 末日开仓跳过是 TSP 报表口径（liquidateAtEnd=true）；跟踪增量口径
            // （false）末日=interior 日，与全区间一次跑的当日行为严格一致
            if ((timeId >= matrix.timeCount() - 1 && options.liquidateAtEnd()) || maxPositions <= 0) {
                return;
            }
            List<double[]> candidates = new ArrayList<>(); // {assetId, score}
            for (int assetId = 0; assetId < matrix.assetCount(); assetId++) {
                if (!matrix.entry(timeId, assetId)) {
                    continue;
                }
                if (positions.containsKey(assetId)) {
                    continue;
                }
                if (soldToday.contains(assetId)) {
                    execution.merge("buy_same_day_reentry", 1L, Long::sum);
                    continue;
                }
                String blocked = canBuy(matrix, config, timeId, assetId);
                if (blocked != null) {
                    execution.merge(blocked, 1L, Long::sum);
                    continue;
                }
                double score = entryScore(matrix, timeId, assetId);
                if (config.scoreMin() != null && score < config.scoreMin()) {
                    execution.merge("buy_score_filter", 1L, Long::sum);
                    continue;
                }
                if (config.scoreMax() != null && score > config.scoreMax()) {
                    execution.merge("buy_score_filter", 1L, Long::sum);
                    continue;
                }
                candidates.add(new double[] {assetId, score});
            }
            // Python list.sort 稳定：score 相同保持 asset 升序
            candidates.sort((x, y) -> Double.compare(y[1], x[1]));
            int slots = maxPositions - positions.size();
            if (slots <= 0) {
                execution.merge("buy_no_slot", (long) candidates.size(), Long::sum);
                return;
            }
            if (candidates.isEmpty()) {
                return;
            }
            List<double[]> selected = candidates.subList(0, Math.min(slots, candidates.size()));
            double marketValueBefore = marketValue();
            double equityBefore = cash + marketValueBefore;
            double targetValue = equityBefore * maxExposurePct / maxPositions;
            double exposureCapacity = equityBefore * maxExposurePct - marketValueBefore;
            if (equityBefore <= 0 || exposureCapacity <= 0 || maxExposurePct <= 0) {
                execution.merge("buy_exposure", (long) selected.size(), Long::sum);
                return;
            }
            int n = selected.size();
            double[] weights = new double[n];
            Arrays.fill(weights, 1.0 / n);
            if (config.positionSizing() == MatcherConfig.PositionSizing.SCORE_WEIGHT) {
                double rawSum = 0.0;
                for (double[] item : selected) {
                    rawSum += Math.max(item[1], 0.0);
                }
                if (rawSum > 0) {
                    for (int i = 0; i < n; i++) {
                        weights[i] = Math.max(selected.get(i)[1], 0.0) / rawSum;
                    }
                }
            }
            // 策略化仓位（M152，上游 simulate_market_matrix 的 policy 分支同位）：
            // compute 按当日 ctx 给候选权重 + 预算缩放，单仓上限/现金/敞口钳制仍在
            // 引擎侧（budget_scale 只缩不放）
            double policyScale = 1.0;
            if (config.positionSizing() == MatcherConfig.PositionSizing.POLICY
                    && config.positionPolicyCompute() != null) {
                Map<String, List<Double>> policyReturns = new HashMap<>();
                for (double[] item : selected) {
                    // 窗口截止到入场信号日（与评分同时刻）——open_t+1 成交日的 K 线
                    // 对决策是未来数据，不得进入（上游同注释口径）
                    int assetId = (int) item[0];
                    int sourceTime = matrix.entrySignalTime(timeId, assetId);
                    if (sourceTime < 0) {
                        sourceTime = timeId;
                    }
                    List<Double> closes = new ArrayList<>();
                    for (int t = Math.max(0, sourceTime - 59); t <= sourceTime; t++) {
                        double closeValue = matrix.close(t, assetId);
                        if (Double.isFinite(closeValue)) {
                            closes.add(closeValue);
                        }
                    }
                    if (closes.size() >= 2) {
                        List<Double> rets = new ArrayList<>(closes.size() - 1);
                        for (int i = 1; i < closes.size(); i++) {
                            rets.add((closes.get(i) - closes.get(i - 1)) / closes.get(i - 1));
                        }
                        policyReturns.put(matrix.symbol(assetId), rets);
                    }
                }
                PolicyOutcome outcome = applyPositionPolicy(config, selected, policyReturns,
                        trades, cash, equityBefore, peak, positions.size(), execution);
                weights = outcome.weights();
                policyScale = outcome.scale();
            }
            double totalBudget = Math.min(Math.min(cash, exposureCapacity), targetValue * n);
            if (policyScale < 1.0) {
                totalBudget = Math.max(totalBudget * policyScale, 0.0);
            }
            for (int i = 0; i < n; i++) {
                int assetId = (int) selected.get(i)[0];
                double entryScore = selected.get(i)[1];
                if (positions.size() >= maxPositions) {
                    execution.merge("buy_no_slot", 1L, Long::sum);
                    break;
                }
                double marketValue = marketValue();
                double equity = cash + marketValue;
                double capacity = equity * maxExposurePct - marketValue;
                double allocation = Math.min(
                        Math.min(Math.min(totalBudget * weights[i], targetValue), cash), capacity);
                if (allocation <= 0) {
                    execution.merge("buy_exposure", 1L, Long::sum);
                    continue;
                }
                double entryPrice = refillPrice(timeId, assetId, "buy",
                        entryPrice(matrix, config, timeId, assetId));
                // M150：hfq 面板价 = 交易所价 × scale；整手约束必须回交易所口径取整
                //（一手成本 = 交易所价 × 100 × 成本系数），份额留在缩放空间
                //（lots×100/scale）以保持「份额 × 面板价 = 交易所金额」恒等。
                // qfq（无 scale 列）走原表达式，逐位不变。
                double shares;
                double lots;
                double entryValue;
                double entryScale = matrix.hfq() ? matrix.scaleAt(timeId, assetId) : 1.0;
                if (matrix.hfq()) {
                    double fillPrice = entryPrice / entryScale;
                    double lotCost = fillPrice * 100 * (1 + buyCostPct);
                    lots = Math.floor(allocation / lotCost);
                    shares = lots * 100 / entryScale;
                    entryValue = NumericCompat.pyRound(lots * lotCost, 2);
                } else {
                    shares = Math.floor(allocation / (entryPrice * (1 + buyCostPct)) / 100) * 100;
                    lots = shares / 100;
                    entryValue = shares * entryPrice * (1 + buyCostPct);
                }
                if (shares <= 0) {
                    execution.merge("buy_lot_size", 1L, Long::sum);
                    continue;
                }
                if (entryValue > cash + 1e-6) {
                    execution.merge("buy_cash", 1L, Long::sum);
                    continue;
                }
                if (entryValue > capacity + 1e-6) {
                    execution.merge("buy_exposure", 1L, Long::sum);
                    continue;
                }
                cash -= entryValue;
                Position pos = new Position();
                pos.entryDate = matrix.timestampLabel(timeId);
                pos.entrySignalDate = signalDate(
                        matrix.entrySignalTime(timeId, assetId), pos.entryDate, matrix);
                pos.entrySignalId = matrix.entrySignalId(matrix.entrySignalCode(timeId, assetId));
                pos.entryPrice = entryPrice;
                pos.entryValue = entryValue;
                pos.shares = shares;
                pos.lots = lots;
                pos.entryScale = entryScale;
                pos.positionPct = equityBefore > 0 ? entryValue / equityBefore : 0.0;
                pos.entryScore = entryScore;
                pos.maxHigh = entryPrice;
                pos.holdDays = 0;
                pos.pendingExitReason = null;
                pos.pendingExitSignalDate = null;
                pos.pendingExitSignalId = null;
                pos.pendingExitNextOpen = false;
                pos.blockedExitDays = 0;
                positions.put(assetId, pos);
            }
        }

        /** _mark_pending + _try_sell（portfolio）：分钟触发（signal_next_minute，仅
         * signal 理由）→ 穿越后下一分钟开盘成交，未穿越挂 pending + 次日开盘续卖；
         * 其余受阻挂单（首阻记 pending_exit、逐日计 blocked）。 */
        private boolean trySell(int timeId, int assetId, String reason, String signalDate,
                                Set<Integer> soldToday, Double overridePrice) {
            String signalId = ExitReasons.SIGNAL.equals(reason)
                    ? matrix.exitSignalId(matrix.exitSignalCode(timeId, assetId)) : null;
            boolean minuteTrigger = config.exitFill() == MatcherConfig.FillPolicy.SIGNAL_NEXT_MINUTE
                    && ExitReasons.SIGNAL.equals(reason);
            if (minuteTrigger && overridePrice == null) {
                Position pos = positions.get(assetId);
                if (pos.pendingExitNextOpen) {
                    // 次日开盘续卖（上游不验价，交由 _can_sell 拦无效价）
                    overridePrice = matrix.open(timeId, assetId);
                } else {
                    Double trigger = minuteTriggerPrice(timeId, assetId);
                    if (trigger == null) {
                        markPending(assetId, reason, signalDate, signalId, true);
                        execution.merge("sell_minute_trigger_fallback", 1L, Long::sum);
                        return false;
                    }
                    overridePrice = trigger;
                }
            }
            String blocked = canSell(matrix, config, timeId, assetId, overridePrice);
            if (blocked != null) {
                markPending(assetId, reason, signalDate, signalId, minuteTrigger);
                execution.merge(blocked, 1L, Long::sum);
                return false;
            }
            sell(timeId, assetId, reason, signalDate, soldToday, overridePrice);
            return true;
        }

        /** _sell（portfolio）：落账 + 记逐笔（exit 价 = 口径价、风控 override 或
         * minute_fill 细化价）。 */
        private void sell(int timeId, int assetId, String reason, String signalDate,
                          Set<Integer> soldToday, Double overridePrice) {
            Position pos = positions.remove(assetId);
            double exitPrice = overridePrice != null ? overridePrice
                    : refillPrice(timeId, assetId, "sell",
                            exitPrice(matrix, config, timeId, assetId));
            // M150：hfq 逐笔回交易所口径展示（上游 exit_price/scale 同式）；
            // 金额在缩放空间算（份额已按 scale 归一，乘积即交易所金额）
            double entryPriceOut = matrix.hfq()
                    ? pos.entryPrice / pos.entryScale : pos.entryPrice;
            double exitPriceOut = matrix.hfq()
                    ? exitPrice / matrix.scaleAt(timeId, assetId) : exitPrice;
            double exitValue = pos.shares * exitPrice * (1 - sellCostPct);
            cash += exitValue;
            double pnlAmount = exitValue - pos.entryValue;
            double pnlPct = pos.entryValue > 0 ? pnlAmount / pos.entryValue : 0.0;
            soldToday.add(assetId);
            trades.add(new TradeRecord(
                    matrix.symbol(assetId), matrix.name(assetId),
                    LocalDate.parse(pos.entryDate), LocalDate.parse(matrix.timestampLabel(timeId)),
                    NumericCompat.pyRound(entryPriceOut, 4), NumericCompat.pyRound(exitPriceOut, 4),
                    NumericCompat.pyRound(pnlPct, 6), pos.holdDays, reason,
                    NumericCompat.pyRound(pos.shares, 4), NumericCompat.pyRound(pos.lots, 2),
                    NumericCompat.pyRound(pos.positionPct, 6),
                    NumericCompat.pyRound(pos.entryValue, 2), NumericCompat.pyRound(exitValue, 2),
                    NumericCompat.pyRound(pnlAmount, 2), NumericCompat.pyRound(pos.entryScore, 2),
                    LocalDate.parse(pos.entrySignalDate), LocalDate.parse(signalDate),
                    pos.blockedExitDays, pos.entrySignalId,
                    ExitReasons.SIGNAL.equals(reason)
                            ? (pos.pendingExitSignalId != null ? pos.pendingExitSignalId
                            : matrix.exitSignalId(matrix.exitSignalCode(timeId, assetId)))
                            : null));
        }

        /** _calc_portfolio_stats_from_values + execution/pending/shape 附带。 */
        private SimStats calcStats() {
            long pendingExitCount = 0;
            for (Position pos : positions.values()) {
                if (pos.pendingExitReason != null) {
                    pendingExitCount++;
                }
            }
            SimStats stats = calcPortfolioStatsFromValues(equityValues, exposureValues, trades,
                    config.initialCapital(), options.includeMonteCarlo());
            return SimStats.builder()
                    .mode(stats.mode()).fullKind(stats.fullKind()).error(stats.error())
                    .nCandidates(stats.nCandidates()).nTrades(stats.nTrades())
                    .nDays(stats.nDays()).avgDailyCandidates(stats.avgDailyCandidates())
                    .avgReturn(stats.avgReturn()).medianReturn(stats.medianReturn())
                    .winRate(stats.winRate()).profitFactor(stats.profitFactor())
                    .best(stats.best()).worst(stats.worst()).avgDuration(stats.avgDuration())
                    .totalReturn(stats.totalReturn()).annualReturn(stats.annualReturn())
                    .maxDrawdown(stats.maxDrawdown()).sharpe(stats.sharpe()).sortino(stats.sortino())
                    .calmar(stats.calmar()).avgPnl(stats.avgPnl()).avgWin(stats.avgWin())
                    .avgLoss(stats.avgLoss()).medianPnl(stats.medianPnl())
                    .avgHoldingDays(stats.avgHoldingDays()).finalEquity(stats.finalEquity())
                    .initialCapital(stats.initialCapital()).avgExposure(stats.avgExposure())
                    .maxExposure(stats.maxExposure()).mcMaxdd(stats.mcMaxddP50(), stats.mcMaxddP95())
                    .pendingExitPositions(pendingExitCount)
                    .marketMatrixShape(List.of(matrix.timeCount(), matrix.assetCount()))
                    .execution(execution)
                    // M16-P1 细分诊断：calcPortfolioStatsFromValues 只见无日期净值
                    // 列表，四项在 Run 态（有 trades/日期化曲线）直接计算
                    .exitReasonStats(StatsDiagnostics.exitReasonStats(trades))
                    .maxConsecutiveLoss(StatsDiagnostics.maxConsecutiveLoss(trades))
                    .periodReturns(StatsDiagnostics.periodReturns(equityCurve))
                    .drawdownSegments(StatsDiagnostics.drawdownSegments(equityCurve))
                    .build();
        }
    }

    // ── 统计计算（移植 _calc_* / _per_trade_block / _sortino / _mc_*） ──

    /** _calc_per_symbol：按 symbol 聚合，total_return 降序（稳定，同值保持首现序）。 */
    public static List<SimResult.SymbolStats> calcPerSymbol(List<TradeRecord> trades) {
        if (trades.isEmpty()) {
            return List.of();
        }
        Map<String, double[]> bySymbol = new LinkedHashMap<>(); // {n, cum, best, worst, wins}
        Map<String, List<Double>> pnlsBySymbol = new LinkedHashMap<>();
        for (TradeRecord trade : trades) {
            double[] agg = bySymbol.computeIfAbsent(trade.symbol(),
                    k -> new double[] {0, 1.0, -999.0, 999.0, 0});
            List<Double> list = pnlsBySymbol.computeIfAbsent(trade.symbol(), k -> new ArrayList<>());
            agg[0]++;
            list.add(trade.pnlPct());
            agg[1] *= (1 + trade.pnlPct());
            agg[2] = Math.max(agg[2], trade.pnlPct());
            agg[3] = Math.min(agg[3], trade.pnlPct());
            if (trade.pnlPct() > 0) {
                agg[4]++;
            }
        }
        List<SimResult.SymbolStats> result = new ArrayList<>();
        for (Map.Entry<String, double[]> entry : bySymbol.entrySet()) {
            double[] agg = entry.getValue();
            result.add(new SimResult.SymbolStats(entry.getKey(), (long) agg[0],
                    NumericCompat.pyRound(agg[1] - 1.0, 4),
                    NumericCompat.pyRound(agg[0] > 0 ? agg[4] / agg[0] : 0.0, 4),
                    NumericCompat.pyRound(agg[2], 4), NumericCompat.pyRound(agg[3], 4)));
        }
        result.sort((x, y) -> Double.compare(y.totalReturn(), x.totalReturn()));
        return result;
    }

    /** _sortino_ratio：下行偏差年化；样本 &lt; 2 → 0.0，无下行波动 → null。 */
    public static Double sortinoRatio(double[] returns) {
        double[] finite = filterFinite(returns);
        if (finite.length < 2) {
            return 0.0;
        }
        double mean = NumericCompat.mean(finite);
        double downsideSum = 0.0;
        for (double v : finite) {
            downsideSum += Math.min(v, 0.0) * Math.min(v, 0.0);
        }
        double downsideDev = Math.sqrt(downsideSum / finite.length);
        if (downsideDev <= 0) {
            return null;
        }
        return mean / downsideDev * SQRT_252;
    }

    /**
     * _mc_drawdown_percentiles：逐笔收益自助重抽样（有放回）估计最大回撤分布。
     * 固定种子 42、默认 1000 次；样本 &lt; 3 返回 {null, null}；大样本按 2M 单元
     * 上限压降模拟次数。返回 {mc_maxdd_p50, mc_maxdd_p95}（p95 = 分布 5 分位），
     * null 以 NaN 表示。
     */
    public static double[] mcDrawdownPercentiles(double[] pnlsIn, int nSims) {
        double[] pnls = filterFinite(pnlsIn);
        for (int i = 0; i < pnls.length; i++) {
            // 单笔 pnl ≤ -100% 会让 cumprod 符号翻转，兜底 clip（TSP 同款防御）
            pnls[i] = Math.max(pnls[i], -0.9999);
        }
        int n = pnls.length;
        if (n < 3) {
            return new double[] {Double.NaN, Double.NaN};
        }
        int effSims = Math.min(nSims, Math.max(200, MONTE_CARLO_CELL_BUDGET / n));
        NumpyPcg64 rng = NumpyPcg64.fromSeed(MONTE_CARLO_SEED);
        long[] indices = rng.integers(0, n, effSims * n);
        double[] maxdds = new double[effSims];
        for (int s = 0; s < effSims; s++) {
            double equity = 1.0;
            double peak = 0.0;
            double minDd = 0.0;
            for (int j = 0; j < n; j++) {
                equity *= 1.0 + pnls[(int) indices[s * n + j]];
                // np.maximum.accumulate 峰值自首样本起（不含 1.0 锚点）
                if (j == 0 || equity > peak) {
                    peak = equity;
                }
                double dd = (equity - peak) / peak;
                if (dd < minDd) {
                    minDd = dd;
                }
            }
            maxdds[s] = minDd;
        }
        return new double[] {
                NumericCompat.pyRound(NumericCompat.percentile(maxdds, 50), 4),
                NumericCompat.pyRound(NumericCompat.percentile(maxdds, 5), 4)};
    }

    /** _per_trade_block：best/worst/median_pnl/avg_holding_days（无成交全 0）。 */
    private static double[] perTradeBlock(double[] pnls, double[] durations) {
        double[] finitePnls = filterFinite(pnls);
        double[] finiteDurations = filterFinite(durations);
        if (finitePnls.length == 0) {
            return new double[] {0.0, 0.0, 0.0, 0.0};
        }
        return new double[] {
                NumericCompat.pyRound(max(finitePnls), 4),
                NumericCompat.pyRound(min(finitePnls), 4),
                NumericCompat.pyRound(NumericCompat.median(finitePnls), 4),
                finiteDurations.length > 0
                        ? NumericCompat.pyRound(NumericCompat.mean(finiteDurations), 1) : 0.0};
    }

    /** _calc_stats（legacy panel 路径统计口径；本票保留供口径完整性 + 单元锁定）。 */
    public static SimStats calcStats(List<TradeRecord> trades, double initialCapital,
                                     LocalDate start, LocalDate end, boolean includeMonteCarlo) {
        if (trades.isEmpty()) {
            return SimStats.builder().totalReturn(0.0).nTrades(0L).build();
        }
        double[] pnls = new double[trades.size()];
        double[] durations = new double[trades.size()];
        for (int i = 0; i < trades.size(); i++) {
            pnls[i] = trades.get(i).pnlPct();
            durations[i] = trades.get(i).duration();
        }
        double cumulative = 1.0;
        for (double p : pnls) {
            cumulative *= (1 + p);
        }
        double totalReturn = cumulative - 1.0;
        long nDays = Math.max(ChronoUnit.DAYS.between(start, end), 1);
        double years = nDays / 365.25;
        double annualReturn = totalReturn > -1.0 && years > 0
                ? Math.pow(1 + totalReturn, 1 / years) - 1 : totalReturn;
        double winRate = countAbove(pnls, 0.0) / (double) pnls.length;
        double avgWin = meanAbove(pnls, 0.0);
        double avgLoss = Math.abs(meanBelowOrEqual(pnls, 0.0));
        double profitFactorRaw = avgLoss > 0 ? avgWin / avgLoss
                : (avgWin > 0 ? Double.POSITIVE_INFINITY : 0.0);
        double equity = initialCapital;
        double peak = initialCapital;
        double maxDd = 0.0;
        for (double p : pnls) {
            equity *= (1 + p);
            peak = Math.max(peak, equity);
            maxDd = Math.min(maxDd, (equity - peak) / peak);
        }
        // 样本标准差（ddof=1）：与主流回测库惯例一致（TSP L3327 同口径）；
        // 单样本 std=nan → 守卫为 0
        double std = NumericCompat.stdSample(pnls);
        double sharpe = pnls.length > 1 && std > 0
                ? NumericCompat.mean(pnls) / std * SQRT_252 : 0.0;
        Double sortino = sortinoRatio(pnls);
        double calmar = Math.abs(maxDd) > 0.001 ? annualReturn / Math.abs(maxDd) : 0.0;
        double[] block = perTradeBlock(pnls, durations);
        Double mcP50 = null;
        Double mcP95 = null;
        if (includeMonteCarlo) {
            double[] mc = mcDrawdownPercentiles(pnls, MONTE_CARLO_SIMS);
            mcP50 = nanToNull(mc[0]);
            mcP95 = nanToNull(mc[1]);
        }
        return SimStats.builder()
                .nTrades((long) trades.size())
                .winRate(NumericCompat.pyRound(winRate, 4))
                .profitFactor(Double.isFinite(profitFactorRaw)
                        ? NumericCompat.pyRound(profitFactorRaw, 2) : null)
                .best(block[0]).worst(block[1])
                .totalReturn(NumericCompat.pyRound(totalReturn, 4))
                .annualReturn(NumericCompat.pyRound(annualReturn, 4))
                .maxDrawdown(NumericCompat.pyRound(maxDd, 4))
                .sharpe(NumericCompat.pyRound(sharpe, 2))
                .sortino(sortino == null ? null : NumericCompat.pyRound(sortino, 2))
                .calmar(NumericCompat.pyRound(calmar, 2))
                .avgPnl(NumericCompat.pyRound(NumericCompat.mean(pnls), 4))
                .avgWin(NumericCompat.pyRound(avgWin, 4))
                .avgLoss(NumericCompat.pyRound(avgLoss, 4))
                .medianPnl(block[2]).avgHoldingDays(block[3])
                .mcMaxdd(mcP50, mcP95)
                .build();
    }

    /** _calc_portfolio_stats_from_values：账户级统计（净值曲线推算）。 */
    private SimStats calcPortfolioStatsFromValues(List<Double> equityValuesIn,
                                                  List<Double> exposureValuesIn,
                                                  List<TradeRecord> trades, double initialCapital,
                                                  boolean includeMonteCarlo) {
        if (equityValuesIn.isEmpty()) {
            return SimStats.builder().totalReturn(0.0).nTrades(0L).build();
        }
        double[] values = toArray(equityValuesIn);
        double[] exposures = toArray(exposureValuesIn);
        double finalEquity = values[values.length - 1];
        double totalReturn = initialCapital > 0 ? finalEquity / initialCapital - 1 : 0.0;
        double[] daily = new double[values.length - 1];
        for (int i = 1; i < values.length; i++) {
            daily[i - 1] = values[i] / values[i - 1] - 1;
        }
        double annualReturn = totalReturn > -1
                ? Math.pow(1 + totalReturn, 252.0 / Math.max(values.length, 1)) - 1 : totalReturn;
        double runningPeak = values[0];
        double maxDrawdown = 0.0;
        for (double v : values) {
            runningPeak = Math.max(runningPeak, v);
            maxDrawdown = Math.min(maxDrawdown, v / runningPeak - 1);
        }
        // 样本标准差（ddof=1）：与主流回测库惯例一致（TSP L3553 同口径）
        double std = NumericCompat.stdSample(daily);
        double sharpe = daily.length > 1 && std > 0
                ? NumericCompat.mean(daily) / std * SQRT_252 : 0.0;
        Double sortino = sortinoRatio(daily);
        double[] pnls = new double[trades.size()];
        double[] durations = new double[trades.size()];
        for (int i = 0; i < trades.size(); i++) {
            pnls[i] = trades.get(i).pnlPct();
            durations[i] = trades.get(i).duration();
        }
        double avgWin = meanAbove(pnls, 0.0);
        double avgLoss = Math.abs(meanBelowOrEqual(pnls, 0.0));
        double[] block = perTradeBlock(pnls, durations);
        Double mcP50 = null;
        Double mcP95 = null;
        if (includeMonteCarlo) {
            double[] mc = mcDrawdownPercentiles(pnls, MONTE_CARLO_SIMS);
            mcP50 = nanToNull(mc[0]);
            mcP95 = nanToNull(mc[1]);
        }
        return SimStats.builder()
                .nTrades((long) trades.size())
                .winRate(NumericCompat.pyRound(
                        pnls.length > 0 ? countAbove(pnls, 0.0) / (double) pnls.length : 0.0, 4))
                .profitFactor(avgLoss > 0 ? NumericCompat.pyRound(avgWin / avgLoss, 2) : null)
                .best(block[0]).worst(block[1])
                .totalReturn(NumericCompat.pyRound(totalReturn, 4))
                .annualReturn(NumericCompat.pyRound(annualReturn, 4))
                .maxDrawdown(NumericCompat.pyRound(maxDrawdown, 4))
                .sharpe(NumericCompat.pyRound(sharpe, 2))
                .sortino(sortino == null ? null : NumericCompat.pyRound(sortino, 2))
                .calmar(Math.abs(maxDrawdown) > 0.001
                        ? NumericCompat.pyRound(annualReturn / Math.abs(maxDrawdown), 2) : 0.0)
                .avgPnl(NumericCompat.pyRound(pnls.length > 0 ? NumericCompat.mean(pnls) : 0.0, 4))
                .avgWin(NumericCompat.pyRound(avgWin, 4))
                .avgLoss(NumericCompat.pyRound(avgLoss, 4))
                .medianPnl(block[2]).avgHoldingDays(block[3])
                .finalEquity(NumericCompat.pyRound(finalEquity, 2))
                .initialCapital(NumericCompat.pyRound(initialCapital, 2))
                .avgExposure(NumericCompat.pyRound(
                        exposures.length > 0 ? NumericCompat.mean(exposures) : 0.0, 4))
                .maxExposure(NumericCompat.pyRound(exposures.length > 0 ? max(exposures) : 0.0, 4))
                .mcMaxdd(mcP50, mcP95)
                .build();
    }

    // ── 撮合共用谓词 ──────────────────────────────────────────────────

    /**
     * 分钟K缓存预加载（TSP _load_minute_for_fills 对偶）：只加载触发格
     * （entry|exit）涉及的 (symbol, date) 对——与回测区间长度解耦，随触发日数量
     * 增长。loader 缺数据返回 null/空表 → 缓存缺席 → 撮合诚实退日K口径。
     */
    private static Map<String, Map<LocalDate, List<MinuteKlineRow>>>
            loadMinuteFillCache(MarketMatrix matrix, MatcherConfig config,
                                MinuteFillLoader loader) {
        if (!config.minuteFill() || loader == null) {
            return Map.of();
        }
        Set<LocalDate> dates = new TreeSet<>();
        Set<String> symbols = new TreeSet<>();
        for (int t = 0; t < matrix.timeCount(); t++) {
            for (int a = 0; a < matrix.assetCount(); a++) {
                if (matrix.entry(t, a) || matrix.exit(t, a)) {
                    dates.add(LocalDate.parse(matrix.timestampLabel(t)));
                    symbols.add(matrix.symbol(a));
                }
            }
        }
        if (dates.isEmpty() || symbols.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<LocalDate, List<MinuteKlineRow>>> cache =
                new LinkedHashMap<>();
        for (String symbol : symbols) {
            for (LocalDate date : dates) {
                List<MinuteKlineRow> rows = loader.load(symbol, date);
                if (rows == null || rows.isEmpty()) {
                    continue;
                }
                cache.computeIfAbsent(symbol, k -> new HashMap<>())
                        .put(date, List.copyOf(rows));
            }
        }
        return cache;
    }

    /** _refill：minute_fill 细化成交价（穿越参考线/VWAP），缓存缺席诚实退日K价。 */
    private static double refill(MarketMatrix matrix, MatcherConfig config,
                                 Map<String, Map<LocalDate, List<MinuteKlineRow>>> minuteCache,
                                 int timeId, int assetId, String side, double dailyPrice) {
        if (!config.minuteFill() || minuteCache.isEmpty()) {
            return dailyPrice;
        }
        Map<LocalDate, List<MinuteKlineRow>> byDate =
                minuteCache.get(matrix.symbol(assetId));
        if (byDate == null) {
            return dailyPrice;
        }
        List<MinuteKlineRow> rows =
                byDate.get(LocalDate.parse(matrix.timestampLabel(timeId)));
        if (rows == null) {
            return dailyPrice;
        }
        // M151：分钟K是交易所（原始）口径，hfq 面板价 = 交易所价 × scale——参考线
        // 除以 scale 回交易所口径比对，细化价乘回 scale 落面板空间（上游 _refill
        // 的 reference/scale 与 precise*scale 同式；qfq scale 恒 1.0，除乘逐位不变）
        double scale = matrix.scaleAt(timeId, assetId);
        double reference = matrix.referencePrice(timeId, assetId) / scale;
        Double precise = resolveMinuteFill(rows, validPrice(reference) ? reference : null, side);
        return precise != null ? precise * scale : dailyPrice;
    }

    /** _minute_trigger_price：分钟收盘向下穿越触发线 → 下一分钟开盘价；无 → null。 */
    private static Double minuteTriggerPrice(MarketMatrix matrix, MatcherConfig config,
                                             Map<String, Map<LocalDate, List<MinuteKlineRow>>> minuteCache,
                                             int timeId, int assetId) {
        if (!config.minuteFill() || minuteCache.isEmpty()) {
            return null;
        }
        Map<LocalDate, List<MinuteKlineRow>> byDate =
                minuteCache.get(matrix.symbol(assetId));
        if (byDate == null) {
            return null;
        }
        List<MinuteKlineRow> rows =
                byDate.get(LocalDate.parse(matrix.timestampLabel(timeId)));
        if (rows == null) {
            return null;
        }
        // M151：参考线回交易所口径比对，触发价乘回 scale 落面板空间（上游
        // _minute_trigger_price 同式；qfq scale 恒 1.0，除乘逐位不变）
        double scale = matrix.scaleAt(timeId, assetId);
        double reference = matrix.referencePrice(timeId, assetId) / scale;
        Double trigger = resolveMinuteExitTrigger(rows, validPrice(reference) ? reference : null);
        return trigger != null ? trigger * scale : null;
    }

    /** 该格建仓是否盘中成交（_intraday_entry；entry_price 逐格覆盖不移植）：
     * minute_fill 且分钟缓存非空 → 盘中——方向保守（多计入峰值 → 早退出）。 */
    private static boolean intradayEntry(MatcherConfig config,
                                         Map<String, Map<LocalDate, List<MinuteKlineRow>>> minuteCache) {
        return config.minuteFill() && !minuteCache.isEmpty();
    }

    /**
     * _resolve_minute_fill：用当日分钟K确定精确成交价；无法确定返回 null（降级日K）。
     * rows 须按时间升序。volume 单位手、amount 单位元 → VWAP = Σamount/(Σvolume×100)
     * （#387：缺 ×100 会放大 100 倍）。
     */
    public static Double resolveMinuteFill(List<MinuteKlineRow> rows,
                                           Double refPrice, String side) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        MinuteKlineRow first = rows.get(0);
        MinuteKlineRow last = rows.get(rows.size() - 1);
        // 有参考线 → 穿越价成交（逻辑同止损：找价格穿越参考线的时刻）
        if (refPrice != null && Double.isFinite(refPrice) && refPrice > 0) {
            if ("sell".equals(side)) {
                // 卖出：价格跌破参考线 → 开盘已低于则按开盘；否则按参考线（低点触及）
                if (isFinitePos(first.open()) && first.open() <= refPrice) {
                    return first.open();
                }
                for (MinuteKlineRow bar : rows) {
                    if (bar.low() <= refPrice) {
                        return refPrice;
                    }
                }
            } else {
                // 买入：价格涨破参考线 → 开盘已高于则按开盘；否则按参考线（高点触及）
                if (isFinitePos(first.open()) && first.open() >= refPrice) {
                    return first.open();
                }
                for (MinuteKlineRow bar : rows) {
                    if (bar.high() >= refPrice) {
                        return refPrice;
                    }
                }
            }
            // 参考线存在但当日分钟K未穿越 → 用收盘（信号确认）
            return Double.isFinite(last.close()) ? last.close() : null;
        }
        // 无参考线 → VWAP（成交额/成交量×100），退化到收盘价
        double totalVolume = 0;
        double totalAmount = 0;
        for (MinuteKlineRow bar : rows) {
            if (bar.volume() != null && Double.isFinite(bar.volume())) {
                totalVolume += bar.volume();
            }
            if (bar.amount() != null && Double.isFinite(bar.amount())) {
                totalAmount += bar.amount();
            }
        }
        if (totalVolume > 0 && totalAmount > 0) {
            return totalAmount / (totalVolume * 100.0);
        }
        return Double.isFinite(last.close()) ? last.close() : null;
    }

    /**
     * _resolve_minute_exit_trigger：分钟收盘向下穿越参考线（前一分 ≥ 线、当分 &lt; 线）
     * 后，返回下一分钟开盘价；无穿越/无下一分钟 → null。
     */
    public static Double resolveMinuteExitTrigger(
            List<MinuteKlineRow> rows, Double refPrice) {
        if (rows == null || rows.size() < 2 || refPrice == null
                || !Double.isFinite(refPrice) || refPrice <= 0) {
            return null;
        }
        for (int i = 0; i < rows.size(); i++) {
            double close = rows.get(i).close();
            // below & previous_above；previous_above[0] = True（上游 np 数组首元同语义）
            boolean below = Double.isFinite(close) && close < refPrice;
            boolean previousAbove = i == 0 || (Double.isFinite(rows.get(i - 1).close())
                    && rows.get(i - 1).close() >= refPrice);
            if (below && previousAbove) {
                int next = i + 1;
                if (next >= rows.size()) {
                    return null;
                }
                Double open = rows.get(next).open();
                return isFinitePos(open) ? open : null;
            }
        }
        return null;
    }

    /** _valid_price 同式（可空包装）：有限且 &gt; 0。 */
    private static boolean isFinitePos(Double value) {
        return value != null && Double.isFinite(value) && value > 0;
    }

    /** _matrix_entry_score：信号源行的 score（无信号源记 0）。 */
    private static double entryScore(MarketMatrix matrix, int timeId, int assetId) {
        int sourceTime = matrix.entrySignalTime(timeId, assetId);
        return sourceTime < 0 ? 0.0 : matrix.score(sourceTime, assetId);
    }

    private static double entryPrice(MarketMatrix matrix, MatcherConfig config, int timeId, int assetId) {
        return config.entryFill() == MatcherConfig.FillPolicy.OPEN_T_PLUS_1
                ? matrix.open(timeId, assetId) : matrix.close(timeId, assetId);
    }

    private static double exitPrice(MarketMatrix matrix, MatcherConfig config, int timeId, int assetId) {
        return config.exitFill() == MatcherConfig.FillPolicy.OPEN_T_PLUS_1
                ? matrix.open(timeId, assetId) : matrix.close(timeId, assetId);
    }

    private static boolean validPrice(double value) {
        return Double.isFinite(value) && value > 0;
    }

    /** 一字板：锁标志 + OHLC 四价一致（容差 max(|close|×1e-4, 0.01 元)）。 */
    private static boolean onePriceLimit(MarketMatrix matrix, int timeId, int assetId, boolean up) {
        if (!matrix.tradable(timeId, assetId)) {
            return false;
        }
        double open = matrix.open(timeId, assetId);
        double high = matrix.high(timeId, assetId);
        double low = matrix.low(timeId, assetId);
        double close = matrix.close(timeId, assetId);
        if (!(validPrice(open) && validPrice(high) && validPrice(low) && validPrice(close))) {
            return false;
        }
        double max = Math.max(Math.max(open, high), Math.max(low, close));
        double min = Math.min(Math.min(open, high), Math.min(low, close));
        // 0.01 元容差是交易所口径绝对值，hfq 面板价下随 scale 放大（上游
        // _one_price_limit 的 0.01*scale_at 同式；qfq scale 恒 1.0 逐位不变）
        boolean same = max - min <= Math.max(Math.abs(close) * 1e-4,
                0.01 * matrix.scaleAt(timeId, assetId));
        boolean locked = up ? matrix.limitUpLocked(timeId, assetId)
                : matrix.limitDownLocked(timeId, assetId);
        return locked && same;
    }

    /** _can_buy：停牌拒单 → 无效价 → close_t 收盘封板禁买 → 一字涨停禁买；
     * 可买返回 null，否则返回拒绝计数键。 */
    private static String canBuy(MarketMatrix matrix, MatcherConfig config, int timeId, int assetId) {
        if (!matrix.tradable(timeId, assetId)) {
            return "buy_suspended";
        }
        if (!validPrice(entryPrice(matrix, config, timeId, assetId))) {
            return "buy_invalid_price";
        }
        if (config.entryFill() == MatcherConfig.FillPolicy.CLOSE_T
                && matrix.limitUpLocked(timeId, assetId)) {
            // close_t 按信号日收盘价成交：收盘封板（含一字）在收盘价的买队排队
            // 现实中排不进，一律拦截——旧实现只拦一字板，尾盘封板股按涨停价
            // 「成交」导致回测收益虚高。open_t+1 按次日开盘成交，不受此限。
            return "buy_limit_up";
        }
        if (onePriceLimit(matrix, timeId, assetId, true)) {
            return "buy_limit_up";
        }
        return null;
    }

    /** _can_sell：停牌拒单 → 无效价 → close_t 收盘封死跌停禁卖 → 一字跌停禁卖。 */
    private static String canSell(MarketMatrix matrix, MatcherConfig config, int timeId, int assetId,
                                  Double overridePrice) {
        if (!matrix.tradable(timeId, assetId)) {
            return "sell_suspended";
        }
        double price = overridePrice != null ? overridePrice
                : exitPrice(matrix, config, timeId, assetId);
        if (!validPrice(price)) {
            return "sell_invalid_price";
        }
        // close_t 按信号日收盘价卖出：收盘封死跌停（含一字）的卖队排队现实中排不出去，
        // 拦截并经 pending_exit 递延到下一可卖日——旧实现只拦一字板，尾盘封板股按跌停价
        // 「卖出」导致亏损被系统性低估（TSP 16ece4686 买入侧涨停拒买的镜像修复）。
        // 日内风控线（override 盘中价）是封板前穿越成交，不受收盘封板影响。
        if (overridePrice == null
                && config.exitFill() == MatcherConfig.FillPolicy.CLOSE_T
                && matrix.limitDownLocked(timeId, assetId)) {
            return "sell_limit_down";
        }
        if (onePriceLimit(matrix, timeId, assetId, false)) {
            return "sell_limit_down";
        }
        return null;
    }

    private record RiskExit(String reason, Double override) {
    }

    /**
     * _risk_exit：止损/移动止损/移动止盈取最高风控线，open 穿线按 open 成交、
     * 盘中穿线按线价成交；固定止盈 open/高点触线成交。
     * entryTime ≥ 0 且等于当日 → 跳过（independent 用）；hasPendingExit → 跳过。
     */
    private static RiskExit riskExit(MarketMatrix matrix, MatcherConfig config, int entryTime,
                                     double entryPrice, double peakPrice, boolean hasPendingExit,
                                     int timeId, int assetId) {
        if (hasPendingExit || entryTime == timeId) {
            return null;
        }
        double openPrice = matrix.open(timeId, assetId);
        double lowPrice = matrix.low(timeId, assetId);
        double highPrice = matrix.high(timeId, assetId);
        List<double[]> lines = new ArrayList<>(); // {linePrice, reasonIndex}
        if (config.stopLossPct() != null) {
            lines.add(new double[] {entryPrice * (1 - Math.abs(config.stopLossPct())), 0.0});
        }
        if (config.trailingStopPct() != null) {
            lines.add(new double[] {peakPrice * (1 - Math.abs(config.trailingStopPct())), 1.0});
        }
        Double activate = config.trailingTakeProfitActivatePct();
        Double drawdown = config.trailingTakeProfitDrawdownPct();
        if (activate != null && drawdown != null && peakPrice > entryPrice
                && peakPrice / entryPrice - 1 >= Math.abs(activate)) {
            lines.add(new double[] {peakPrice * (1 - Math.abs(drawdown)), 2.0});
        }
        List<double[]> validLines = new ArrayList<>();
        for (double[] line : lines) {
            // _valid_price：finite 且 > 0（线价 ≤ 0 的配置被剔除，engine.py:953）
            if (Double.isFinite(line[0]) && line[0] > 0) {
                validLines.add(line);
            }
        }
        if (!validLines.isEmpty()) {
            // Python max(key=line)：并列取先出现者（stop_loss > trailing_stop > trailing_tp）
            double[] top = validLines.get(0);
            for (double[] line : validLines) {
                if (line[0] > top[0]) {
                    top = line;
                }
            }
            String reason = top[1] == 0.0 ? ExitReasons.STOP_LOSS
                    : top[1] == 1.0 ? ExitReasons.TRAILING_STOP : ExitReasons.TRAILING_TAKE_PROFIT;
            double stopPrice = top[0];
            if (Double.isFinite(openPrice) && openPrice <= stopPrice) {
                return new RiskExit(reason, openPrice);
            }
            if (Double.isFinite(lowPrice) && lowPrice <= stopPrice) {
                return new RiskExit(reason, stopPrice);
            }
        }
        if (config.takeProfitPct() != null) {
            double takeProfit = entryPrice * (1 + Math.abs(config.takeProfitPct()));
            if (Double.isFinite(openPrice) && openPrice >= takeProfit) {
                return new RiskExit(ExitReasons.TAKE_PROFIT, openPrice);
            }
            if (Double.isFinite(highPrice) && highPrice >= takeProfit) {
                return new RiskExit(ExitReasons.TAKE_PROFIT, takeProfit);
            }
        }
        return null;
    }

    /** 信号日期：signal_time ≥ 0 取信号源行日期，否则回落当日（_signal_date）。 */
    private static String signalDate(int signalTime, String fallback, MarketMatrix matrix) {
        return signalTime >= 0 ? matrix.timestampLabel(signalTime) : fallback;
    }

    /** 收益分布直方图（-20%~+20% 共 20 格，np.histogram 均匀分箱含边缘修正）。 */
    private static List<SimStats.ReturnBin> returnDistribution(double[] pnls) {
        double lo = -0.20;
        double hi = 0.20;
        int nbins = 20;
        double step = (hi - lo) / nbins;
        double[] bins = new double[nbins + 1];
        for (int i = 0; i < nbins; i++) {
            bins[i] = lo + step * i;
        }
        bins[nbins] = hi;
        int[] counts = new int[nbins];
        double norm = nbins / (hi - lo);
        for (double v : pnls) {
            double clipped = Math.min(Math.max(v, lo), hi);
            if (!(clipped >= lo && clipped <= hi)) {
                continue;
            }
            int idx = (int) ((clipped - lo) * norm);
            if (idx == nbins) {
                idx -= 1;
            }
            if (clipped < bins[idx]) {
                idx -= 1;
            }
            if (clipped >= bins[idx + 1] && idx != nbins - 1) {
                idx += 1;
            }
            counts[idx]++;
        }
        List<SimStats.ReturnBin> out = new ArrayList<>();
        for (int i = 0; i < nbins; i++) {
            String range = String.format("%+.0f~%+.0f%%", bins[i] * 100, bins[i + 1] * 100);
            out.add(new SimStats.ReturnBin(range, counts[i],
                    NumericCompat.pyRound(counts[i] / (double) pnls.length, 4)));
        }
        return out;
    }

    // ── 小工具 ────────────────────────────────────────────────────────

    private static double[] toArray(List<Double> values) {
        double[] out = new double[values.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = values.get(i);
        }
        return out;
    }

    private static double[] filterFinite(double[] values) {
        int n = 0;
        double[] out = new double[values.length];
        for (double v : values) {
            if (Double.isFinite(v)) {
                out[n++] = v;
            }
        }
        return n == values.length ? out : Arrays.copyOf(out, n);
    }

    private static double max(double[] values) {
        double max = values[0];
        for (double v : values) {
            max = Math.max(max, v);
        }
        return max;
    }

    private static double min(double[] values) {
        double min = values[0];
        for (double v : values) {
            min = Math.min(min, v);
        }
        return min;
    }

    private static long countAbove(double[] values, double threshold) {
        long count = 0;
        for (double v : values) {
            if (v > threshold) {
                count++;
            }
        }
        return count;
    }

    private static double meanAbove(double[] values, double threshold) {
        double sum = 0.0;
        long count = 0;
        for (double v : values) {
            if (v > threshold) {
                sum += v;
                count++;
            }
        }
        return count > 0 ? sum / count : 0.0;
    }

    private static double meanBelowOrEqual(double[] values, double threshold) {
        double sum = 0.0;
        long count = 0;
        for (double v : values) {
            if (v <= threshold) {
                sum += v;
                count++;
            }
        }
        return count > 0 ? sum / count : 0.0;
    }

    private static Double nanToNull(double value) {
        return Double.isNaN(value) ? null : value;
    }

    private static Map<String, Long> independentExecutionStats(long buyNoNextBar) {
        Map<String, Long> execution = new LinkedHashMap<>();
        execution.put("buy_invalid_price", 0L);
        execution.put("buy_suspended", 0L);
        execution.put("buy_limit_up", 0L);
        execution.put("buy_score_filter", 0L);
        execution.put("buy_no_next_bar", buyNoNextBar);
        execution.put("sell_invalid_price", 0L);
        execution.put("sell_suspended", 0L);
        execution.put("sell_limit_down", 0L);
        execution.put("sell_no_future", 0L);
        execution.put("pending_exit", 0L);
        execution.put("sell_minute_trigger_fallback", 0L);
        return execution;
    }

    private static Map<String, Long> portfolioExecutionStats() {
        Map<String, Long> execution = new LinkedHashMap<>();
        execution.put("buy_invalid_price", 0L);
        execution.put("buy_suspended", 0L);
        execution.put("buy_limit_up", 0L);
        execution.put("buy_no_slot", 0L);
        execution.put("buy_cash", 0L);
        execution.put("buy_lot_size", 0L);
        execution.put("buy_same_day_reentry", 0L);
        execution.put("buy_exposure", 0L);
        execution.put("buy_score_filter", 0L);
        execution.put("sell_invalid_price", 0L);
        execution.put("sell_suspended", 0L);
        execution.put("sell_limit_down", 0L);
        execution.put("pending_exit", 0L);
        execution.put("sell_minute_trigger_fallback", 0L);
        return execution;
    }

    private static SimResult emptyResult() {
        return new SimResult(List.of(), List.of(), List.of(), List.of(),
                SimStats.builder().error("no data or no signals").build());
    }

    /** 持仓状态（portfolio 路径可变内部态）。 */
    private static final class Position {
        String entryDate;
        String entrySignalDate;
        String entrySignalId;
        double entryPrice;
        double entryValue;
        double shares;
        double lots;
        /** M150：入场时的 cum_t（hfq 用；qfq 恒 1.0）——逐笔成交价回交易所口径要它。 */
        double entryScale = 1.0;
        double positionPct;
        double entryScore;
        double maxHigh;
        int holdDays;
        String pendingExitReason;
        String pendingExitSignalDate;
        String pendingExitSignalId;
        boolean pendingExitNextOpen;
        int blockedExitDays;
    }

    /** 独立候选持仓状态（independent 路径可变内部态）。 */
    private static final class IndependentPosition {
        int entryTime;
        String entryDate;
        String entrySignalDate;
        String entrySignalId;
        double entryPrice;
        double entryScore;
        int holdDays;
        double maxHigh;
        String pendingExitReason;
        String pendingExitSignalDate;
        String pendingExitSignalId;
        boolean pendingExitNextOpen;
        int blockedExitDays;
    }
}
