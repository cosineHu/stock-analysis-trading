package com.cosine.stock.domain.factor;

import com.cosine.stock.domain.backtest.NumericCompat;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 因子检验服务（票 M4-07，TSP {@code app/backtest/factor.py} FactorBacktestService
 * 纯计算核心移植，baseline e9359c4fa77e；1307 行域内静态管线 → 本类纯函数）。
 *
 * <p><b>边界声明</b>：纯计算不调撮合路径（spec Testing Decisions——输入内存面板 +
 * 配置，输出结果对象，无 Spring/IO）；面板装载/因子物化在 app 层
 * （FactorPanelLoader/FactorMaterializer 同一条补算路径）。regime 统计依赖环境
 * 分类时序（regime_by_date），本仓环境管线未接线——与 TSP 生产 API 同形
 * （api 层从不传 regime_by_date → regime_stats 恒空列表），参数位留待数据面。
 *
 * <p><b>管线</b>（_evaluate_panel 逐段移植）：共享次期收益预计算（全局交易日轴
 * JOIN，horizon 1/3/5 前瞻 + 调仓期收益 weekly=ISO 周首交易日/monthly=月首交易日，
 * 仅调仓日行有效、目标日缺价 → null）→ 因子有效行过滤（非 null 且有限）→ 逐日
 * 截面 Spearman IC（平均秩 Pearson，零方差/单点 NaN 剔除）→ IC 统计（mean/
 * std ddof=0/IR 门限 1e-8/胜率）→ 年度 IC / IC 衰减 → tie-aware 分位分组
 * （floor((rank−1)·n/count)+1 夹取，并列秩不拆组）→ 分组净值（等权/因子强度
 * 加权，逐期扣往返成本，cumprod null 补 0）→ 分组统计（年化/最大回撤
 * peak=max(历史峰,1)/周期收益夏普，年化系数随调仓频率 252/52/12）→ 换手率
 * （最高组逐日归一权重平均绝对变动×0.5）→ 理论多空组合（最高组−最低组 50/50
 * 两腿，executable_short=false）。
 *
 * <p><b>数值口径</b>：分组/多空 sharpe 用<b>样本标准差</b>（ddof=1，与
 * engine/上游口径一致）；IC 统计（ic_std/年度 IC）保持总体口径 ddof=0 不随动
 * （TSP factor.py:638/:787 同为 ddof=0）。全部 round 走 {@link NumericCompat#pyRound}（Python
 * round-half-even，对拍纪律）；舍入位置与 TSP 逐一一致（group_stats sharpe 2 位、
 * long_short sharpe 4 位、其余 4 位）——分组统计/多空由<b>未舍入</b>净值序列驱动，
 * 舍入只发生在对外 NavPoint 装配（factor.py L611-616：group_nav 未舍入直接喂
 * _calc_group_stats/_calc_long_short，_round_nav 在 FactorResult 装配层）；
 * metrics_v2 的 t/p/q 以<b>舍入后</b>的 IC 序列计算（factor.py run_batch 同口径）。
 */
public final class FactorBacktestService {

    /** 检验面板预热自然日数（factor.py FACTOR_WARMUP_DAYS；本仓检验端点用全历史窗装载，常量留作语义登记）。 */
    public static final int FACTOR_WARMUP_DAYS = 120;
    public static final String METHODOLOGY_VERSION = "factor_v2";
    private static final int[] DAILY_FORWARD_HORIZONS = {1, 3, 5};
    private static final double IR_EPSILON = 1e-8;

    private FactorBacktestService() {
    }

    /** 检验配置（factor.py FactorConfig 逐字段镜像）。 */
    public record EvalConfig(String factorName, List<String> symbols, LocalDate start, LocalDate end,
                             int nGroups, String rebalance, String weight,
                             double feesPct, double slippageBps, String assetType,
                             Double commissionPct, Double stampTaxPct) {
    }

    /** IC 日点（ic 为未舍入原始值；展示/metrics 用 {@link FactorEvalResult#roundedIcs()}）。 */
    public record IcPoint(LocalDate date, double ic) {
    }

    public record YearlyIc(int year, Double icMean, Double ir, Double winRate, int nDates) {
    }

    public record IcDecay(int horizon, Double icMean, int nDates) {
    }

    public record GroupStat(int group, String label, Double totalReturn, Double annualReturn,
                            Double maxDrawdown, Double sharpe, Double winRate) {
    }

    /** 分组净值点（groups 键 = Q1..Qn 升序；值已 4 位舍入）。 */
    public record NavPoint(LocalDate date, Map<String, Double> groups) {

        public NavPoint {
            groups = Map.copyOf(groups);   // 可变 Map 入 record 的防御性约定（审查教训）
        }
    }

    public record LongShortNavPoint(LocalDate date, double value) {
    }

    public record LongShortStats(Double totalReturn, Double maxDrawdown, Double sharpe,
                                 String topGroup, String bottomGroup,
                                 String portfolioType, boolean executableShort) {
    }

    /**
     * 检验结果（error 非 null = 无数据/过滤后为空等业务失败——TSP 以 200 + error
     * 字段返回，不抛 HTTP 异常）。
     */
    public record FactorEvalResult(
            List<IcPoint> icSeries,
            Double icMean, Double icStd, Double ir, Double icWinRate,
            List<YearlyIc> yearlyIc, List<IcDecay> icDecay,
            List<GroupStat> groupStats, List<NavPoint> groupNav,
            LongShortStats longShortStats, List<LongShortNavPoint> longShortNav,
            Double coverage, Double turnover, Double longShortSharpe,
            int nSymbols, int nDates, String error) {

        /** 空结果（业务失败）。 */
        public static FactorEvalResult error(String message) {
            return new FactorEvalResult(List.of(), null, null, null, null,
                    List.of(), List.of(), List.of(), List.of(), null, List.of(),
                    null, null, null, 0, 0, message);
        }

        /** 舍入后 IC 序列（metrics_v2 输入——factor.py 用 ic_series 的 round4 值）。 */
        public double[] roundedIcs() {
            double[] out = new double[icSeries.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = round(icSeries.get(i).ic(), 4);
            }
            return out;
        }
    }

    /**
     * 执行因子检验。
     *
     * @param matrix       面板（(symbol,date) 升序；需含 close 列；含预热段）
     * @param factorValues 因子值（面板全长对齐；NaN/Inf = 无效）
     * @param config       检验配置
     * @param tradingDates 全局交易日轴（≤ end；null → 面板基准日期兜底——
     *                     factor.py _global_trading_dates 缺席分支同语义）
     */
    public static FactorEvalResult evaluate(FactorMatrix matrix, double[] factorValues,
                                            EvalConfig config, List<LocalDate> tradingDates) {
        int rowCount = matrix.rowCount();
        double[] close = matrix.columnRaw("close");
        if (close == null) {
            return FactorEvalResult.error("enriched 数据缺少收盘价 close");
        }
        LocalDate start = config.start();
        LocalDate end = config.end();

        // ── 共享次期收益（_attach_shared_next_return）：基准行 = 区间内 close 有效行
        Map<String, Double> closeAt = new LinkedHashMap<>();
        int priceRows = 0;
        for (int row = 0; row < rowCount; row++) {
            LocalDate date = matrix.date(row);
            if (date.isBefore(start) || date.isAfter(end)) {
                continue;
            }
            double c = close[row];
            if (!Double.isNaN(c) && !Double.isInfinite(c) && c > 0) {
                priceRows++;
                closeAt.put(matrix.symbol(row) + "\u0000" + date, c);
            }
        }

        // 交易日轴（区间内）：全局轴优先，面板基准日期兜底
        TreeSet<LocalDate> allDates = new TreeSet<>();
        if (tradingDates != null) {
            for (LocalDate d : tradingDates) {
                if (!d.isBefore(start) && !d.isAfter(end)) {
                    allDates.add(d);
                }
            }
        } else {
            for (String key : closeAt.keySet()) {
                allDates.add(LocalDate.parse(key.substring(key.indexOf('\u0000') + 1)));
            }
        }
        List<LocalDate> axis = new ArrayList<>(allDates);

        // 前瞻/调仓期收益（调仓日轴 = 面板有效 close 行日期集——_calc_period_return
        // 的 base 日期口径，非全局交易日轴；仅 symbols 子集月首整体停牌时分叉）
        double[][] forward = forwardAll(matrix, closeAt, axis, start, end);
        TreeSet<LocalDate> baseDates = new TreeSet<>();
        for (String key : closeAt.keySet()) {
            baseDates.add(LocalDate.parse(key.substring(key.indexOf('\u0000') + 1)));
        }
        double[] nextReturn = "daily".equals(config.rebalance())
                ? forward[0]
                : periodReturns(matrix, closeAt, new ArrayList<>(baseDates), config.rebalance(),
                        start, end);

        // ── 因子有效行（price_panel ∩ factor 非 null 且有限）
        List<Integer> panelRows = new ArrayList<>();
        for (int row = 0; row < rowCount; row++) {
            LocalDate date = matrix.date(row);
            if (date.isBefore(start) || date.isAfter(end)) {
                continue;
            }
            double c = close[row];
            if (Double.isNaN(c) || Double.isInfinite(c) || c <= 0) {
                continue;
            }
            double f = factorValues[row];
            if (!Double.isNaN(f) && !Double.isInfinite(f)) {
                panelRows.add(row);
            }
        }
        if (panelRows.isEmpty()) {
            return FactorEvalResult.error("过滤后无有效数据");
        }
        Double coverage = priceRows > 0 ? round(panelRows.size() / (double) priceRows, 4) : null;
        Set<String> symbols = new TreeSet<>();
        Set<LocalDate> dates = new TreeSet<>();
        for (int row : panelRows) {
            symbols.add(matrix.symbol(row));
            dates.add(matrix.date(row));
        }

        // ── 1. IC 分析
        List<IcPoint> icSeries = calcIc(matrix, factorValues, nextReturn, panelRows);
        double[] ics = new double[icSeries.size()];
        for (int i = 0; i < ics.length; i++) {
            ics[i] = icSeries.get(i).ic();
        }
        Double icMean = ics.length == 0 ? null : NumericCompat.mean(ics);
        Double icStd = ics.length == 0 ? null : NumericCompat.std(ics);   // ddof=0
        Double ir = icMean != null && icStd != null && icStd > IR_EPSILON ? icMean / icStd : null;
        Double icWinRate = ics.length == 0 ? null : winRate(ics);
        List<YearlyIc> yearlyIc = calcYearlyIc(icSeries);
        List<IcDecay> icDecay = calcIcDecay(matrix, factorValues, panelRows, forward);

        // ── 2. 分层回测
        Groups groups = addGroups(matrix, factorValues, panelRows, config.nGroups());
        GroupNavSeries groupNav = calcGroupNav(matrix, groups, nextReturn, config);
        List<GroupStat> groupStats = calcGroupStats(groupNav.raw(), start, end, config.rebalance());
        Double turnover = calcTurnover(matrix, groups, nextReturn, config);

        // ── 3. 理论因子多空组合
        LongShort longShort = calcLongShort(groupNav, config);
        Double longShortSharpe = longShort.stats() == null ? null : longShort.stats().sharpe();

        return new FactorEvalResult(List.copyOf(icSeries), round4OrNull(icMean),
                round4OrNull(icStd), round4OrNull(ir), round4OrNull(icWinRate),
                List.copyOf(yearlyIc), List.copyOf(icDecay), List.copyOf(groupStats),
                List.copyOf(groupNav.rounded()), longShort.stats(), List.copyOf(longShort.nav()),
                coverage, round4OrNull(turnover), longShortSharpe,
                symbols.size(), dates.size(), null);
    }

    // ── 前瞻/调仓期收益 ──────────────────────────────────────────────────

    /** 全部 horizon 前瞻收益（IC 衰减与 daily 次期收益共用一次查表）。 */
    private static double[][] forwardAll(FactorMatrix matrix, Map<String, Double> closeAt,
                                         List<LocalDate> axis, LocalDate start, LocalDate end) {
        double[][] out = new double[DAILY_FORWARD_HORIZONS.length][];
        for (int h = 0; h < DAILY_FORWARD_HORIZONS.length; h++) {
            int horizon = DAILY_FORWARD_HORIZONS[h];
            double[] values = nanOf(matrix.rowCount());
            if (axis.size() > horizon) {
                Map<LocalDate, LocalDate> dateMap = new LinkedHashMap<>();
                for (int i = 0; i + horizon < axis.size(); i++) {
                    dateMap.put(axis.get(i), axis.get(i + horizon));
                }
                fillReturn(matrix, values, dateMap, closeAt, start, end);
            }
            out[h] = values;
        }
        return out;
    }

    /**
     * 调仓期收益（_calc_period_return）：weekly 调仓日 = 每 ISO 周首个交易日、
     * monthly = 每月首个交易日；仅调仓日行有效 = 下一调仓日 close / 当日 close − 1。
     * 调仓日取自面板有效 close 行日期集（axis 入参 = base 日期口径，factor.py:890）。
     */
    private static double[] periodReturns(FactorMatrix matrix, Map<String, Double> closeAt,
                                          List<LocalDate> axis, String rebalance,
                                          LocalDate start, LocalDate end) {
        double[] out = nanOf(matrix.rowCount());
        TreeSet<LocalDate> rebalanceDates = new TreeSet<>();
        if ("weekly".equals(rebalance)) {
            Set<Long> seenWeeks = new LinkedHashSet<>();
            for (LocalDate d : axis) {
                long week = (long) d.get(IsoFields.WEEK_BASED_YEAR) * 100
                        + d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
                if (seenWeeks.add(week)) {
                    rebalanceDates.add(d);
                }
            }
        } else {   // monthly（上游 else 分支同款：非 weekly 一律按月）
            Set<String> seenMonths = new LinkedHashSet<>();
            for (LocalDate d : axis) {
                if (seenMonths.add(d.toString().substring(0, 7))) {
                    rebalanceDates.add(d);
                }
            }
        }
        if (rebalanceDates.isEmpty()) {
            return out;
        }
        List<LocalDate> reb = new ArrayList<>(rebalanceDates);
        Map<LocalDate, LocalDate> nextReb = new LinkedHashMap<>();
        for (int i = 0; i + 1 < reb.size(); i++) {
            nextReb.put(reb.get(i), reb.get(i + 1));
        }
        fillReturn(matrix, out, nextReb, closeAt, start, end);
        return out;
    }

    /** 按 (symbol,date)→目标日 映射填充收益（基准行 close 无效 → 无收益）。 */
    private static void fillReturn(FactorMatrix matrix, double[] out,
                                   Map<LocalDate, LocalDate> dateMap,
                                   Map<String, Double> closeAt,
                                   LocalDate start, LocalDate end) {
        double[] close = matrix.columnRaw("close");
        for (int row = 0; row < matrix.rowCount(); row++) {
            LocalDate date = matrix.date(row);
            if (date.isBefore(start) || date.isAfter(end)) {
                continue;
            }
            double c = close[row];
            if (Double.isNaN(c) || Double.isInfinite(c) || c <= 0) {
                continue;
            }
            LocalDate target = dateMap.get(date);
            if (target == null) {
                continue;
            }
            Double targetClose = closeAt.get(matrix.symbol(row) + "\u0000" + target);
            if (targetClose != null) {
                out[row] = targetClose / c - 1.0;
            }
        }
    }

    // ── IC 分析 ──────────────────────────────────────────────────────────

    /** 逐交易日截面 Spearman IC（次期收益非空行；零方差/单点 → NaN 剔除）。 */
    private static List<IcPoint> calcIc(FactorMatrix matrix, double[] factorValues,
                                        double[] nextReturn, List<Integer> panelRows) {
        TreeMap<LocalDate, List<Integer>> byDate = new TreeMap<>();
        for (int row : panelRows) {
            if (!Double.isNaN(nextReturn[row])) {
                byDate.computeIfAbsent(matrix.date(row), d -> new ArrayList<>()).add(row);
            }
        }
        List<IcPoint> points = new ArrayList<>();
        for (Map.Entry<LocalDate, List<Integer>> e : byDate.entrySet()) {
            double ic = spearman(e.getValue(), factorValues, nextReturn);
            if (!Double.isNaN(ic) && !Double.isInfinite(ic)) {
                points.add(new IcPoint(e.getKey(), ic));
            }
        }
        return points;
    }

    /** 年度 IC（std ddof=0；ir 门限 1e-8；win_rate = ic>0 占比）。 */
    private static List<YearlyIc> calcYearlyIc(List<IcPoint> icSeries) {
        TreeMap<Integer, List<Double>> byYear = new TreeMap<>();
        for (IcPoint p : icSeries) {
            byYear.computeIfAbsent(p.date().getYear(), y -> new ArrayList<>()).add(p.ic());
        }
        List<YearlyIc> out = new ArrayList<>();
        for (Map.Entry<Integer, List<Double>> e : byYear.entrySet()) {
            double[] values = toArray(e.getValue());
            double mean = NumericCompat.mean(values);
            double std = NumericCompat.std(values);   // ddof=0；单元素 = 0.0
            out.add(new YearlyIc(e.getKey(), round(mean, 4),
                    std > IR_EPSILON ? round(mean / std, 4) : null,
                    round(winRate(values), 4), values.length));
        }
        return out;
    }

    /**
     * IC 衰减（horizon 1/3/5 前瞻 Rank IC 均值与有效日数）。秩在全日期组上计算、
     * 相关在双非空对上求值（Polars corr 逐对剔除 null——与 _calc_ic 的先过滤再
     * 秩不同：衰减口径下因子秩含次期收益缺失行，golden 锁定该差异）。
     */
    private static List<IcDecay> calcIcDecay(FactorMatrix matrix, double[] factorValues,
                                             List<Integer> panelRows, double[][] forward) {
        TreeMap<LocalDate, List<Integer>> byDate = new TreeMap<>();
        for (int row : panelRows) {
            byDate.computeIfAbsent(matrix.date(row), d -> new ArrayList<>()).add(row);
        }
        List<IcDecay> out = new ArrayList<>();
        for (int h = 0; h < DAILY_FORWARD_HORIZONS.length; h++) {
            double[] returns = forward[h];
            List<Double> ics = new ArrayList<>();
            for (List<Integer> rows : byDate.values()) {
                double[] f = new double[rows.size()];
                for (int i = 0; i < rows.size(); i++) {
                    f[i] = factorValues[rows.get(i)];
                }
                double[] factorRanks = FactorTrialIc.averageRanks(f);
                // 前瞻非空子集的收益秩（Polars rank 对 null 不赋秩）
                int valid = 0;
                for (int i = 0; i < rows.size(); i++) {
                    if (!Double.isNaN(returns[rows.get(i)])) {
                        valid++;
                    }
                }
                if (valid < 2) {
                    continue;   // <2 个有效对 → corr null（零方差/样本不足同面）
                }
                double[] r = new double[valid];
                int k = 0;
                for (int i = 0; i < rows.size(); i++) {
                    if (!Double.isNaN(returns[rows.get(i)])) {
                        r[k++] = returns[rows.get(i)];
                    }
                }
                double[] returnRanks = FactorTrialIc.averageRanks(r);
                double[] fr = new double[valid];
                k = 0;
                for (int i = 0; i < rows.size(); i++) {
                    if (!Double.isNaN(returns[rows.get(i)])) {
                        fr[k] = factorRanks[i];
                        k++;
                    }
                }
                double ic = FactorTrialIc.pearson(fr, returnRanks);
                if (!Double.isNaN(ic) && !Double.isInfinite(ic)) {
                    ics.add(ic);
                }
            }
            out.add(new IcDecay(DAILY_FORWARD_HORIZONS[h],
                    ics.isEmpty() ? null : round(NumericCompat.mean(toArray(ics)), 4),
                    ics.size()));
        }
        return out;
    }

    /** Spearman = 平均秩 Pearson（FactorTrialIc 同一底座）。 */
    private static double spearman(List<Integer> rows, double[] a, double[] b) {
        double[] x = new double[rows.size()];
        double[] y = new double[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            x[i] = a[rows.get(i)];
            y[i] = b[rows.get(i)];
        }
        return FactorTrialIc.pearson(FactorTrialIc.averageRanks(x), FactorTrialIc.averageRanks(y));
    }

    // ── 分组 ─────────────────────────────────────────────────────────────

    /** 分组中间态（tie-aware 桶 + 因子强度；group/strength 与面板行对齐）。 */
    record Groups(List<Integer> rows, String[] group, double[] strength) {
    }

    /**
     * tie-aware 截面分组（_add_groups 逐语义）：group = Q{clamp(floor((rank−1)·n/
     * count)+1, 1, n)}（并列秩不拆组）；strength = |rank − (count+1)/2| + 0.5。
     */
    private static Groups addGroups(FactorMatrix matrix, double[] factorValues,
                                    List<Integer> panelRows, int nGroups) {
        TreeMap<LocalDate, List<Integer>> byDate = new TreeMap<>();
        for (int row : panelRows) {
            byDate.computeIfAbsent(matrix.date(row), d -> new ArrayList<>()).add(row);
        }
        String[] group = new String[matrix.rowCount()];
        double[] strength = new double[matrix.rowCount()];
        for (List<Integer> rows : byDate.values()) {
            double[] f = new double[rows.size()];
            for (int i = 0; i < rows.size(); i++) {
                f[i] = factorValues[rows.get(i)];
            }
            double[] ranks = FactorTrialIc.averageRanks(f);
            int count = rows.size();
            for (int i = 0; i < rows.size(); i++) {
                int row = rows.get(i);
                int bucket = (int) Math.floor((ranks[i] - 1.0) * nGroups / count) + 1;
                bucket = Math.max(1, Math.min(nGroups, bucket));
                group[row] = "Q" + bucket;
                strength[row] = Math.abs(ranks[i] - (count + 1) / 2.0) + 0.5;
            }
        }
        return new Groups(panelRows, group, strength);
    }

    private static int groupSortKey(String group) {
        try {
            return Integer.parseInt(group.substring(1));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** 往返成本（_round_trip_cost）：2×佣金（未设回退 fees）+ 印花税 + 2×滑点。 */
    private static double roundTripCost(EvalConfig config) {
        double commission = config.commissionPct() != null ? config.commissionPct() : config.feesPct();
        double stampTax = config.stampTaxPct() != null ? config.stampTaxPct() : 0.0;
        return 2.0 * commission + stampTax + 2.0 * config.slippageBps() / 10_000.0;
    }

    /** 成员权重（factor_weight = max(strength, 1.0)；equal = 1.0）。 */
    private static double rawWeight(Groups groups, int row, boolean factorWeight) {
        if (!factorWeight) {
            return 1.0;
        }
        return groups.strength()[row] > 0 ? groups.strength()[row] : 1.0;
    }

    // ── 分组净值 ─────────────────────────────────────────────────────────

    /**
     * 分组净值序列（_calc_group_nav → _round_nav 拆层）：{@code raw} 为<b>未舍入</b>
     * 净值（驱动分组统计/多空——factor.py L611-616 同序：group_nav 未舍入直接喂
     * _calc_group_stats/_calc_long_short）；{@code rounded} 为 4 位舍入后的装配面
     * （_round_nav 同位，仅对外 payload）。
     */
    record GroupNavSeries(List<LocalDate> dates, List<Map<String, Double>> raw,
                          List<NavPoint> rounded) {

        static final GroupNavSeries EMPTY = new GroupNavSeries(List.of(), List.of(), List.of());
    }

    /**
     * 分组净值（_calc_group_nav）：eligible = 次期收益非空行；(date,group) 聚合
     * （等权 mean / 因子强度加权 Σ(r·w)/Σw）→ 扣往返成本 → 日期升序 cumprod
     * （缺组日收益补 0——pivot fill_null(0) 同语义）。舍入只发生在 rounded 装配。
     */
    private static GroupNavSeries calcGroupNav(FactorMatrix matrix, Groups groups,
                                               double[] nextReturn, EvalConfig config) {
        double cost = roundTripCost(config);
        boolean factorWeight = "factor_weight".equals(config.weight());
        TreeMap<LocalDate, TreeMap<String, double[]>> agg = new TreeMap<>();
        Set<String> groupLabels = new TreeSet<>();
        for (int i = 0; i < groups.rows().size(); i++) {
            int row = groups.rows().get(i);
            double ret = nextReturn[row];
            if (Double.isNaN(ret)) {
                continue;
            }
            String label = groups.group()[row];
            groupLabels.add(label);
            double w = rawWeight(groups, row, factorWeight);
            double[] acc = agg.computeIfAbsent(matrix.date(row), d -> new TreeMap<>())
                    .computeIfAbsent(label, g -> new double[2]);
            acc[0] += ret * w;
            acc[1] += w;
        }
        if (agg.isEmpty()) {
            return GroupNavSeries.EMPTY;
        }
        List<String> labels = new ArrayList<>(groupLabels);
        labels.sort((a, b) -> groupSortKey(a) - groupSortKey(b));

        Map<String, Double> navs = new LinkedHashMap<>();
        for (String label : labels) {
            navs.put(label, 1.0);
        }
        List<LocalDate> dates = new ArrayList<>(agg.size());
        List<Map<String, Double>> raw = new ArrayList<>(agg.size());
        List<NavPoint> rounded = new ArrayList<>(agg.size());
        for (Map.Entry<LocalDate, TreeMap<String, double[]>> e : agg.entrySet()) {
            for (String label : labels) {
                double[] acc = e.getValue().get(label);
                double ret = acc == null ? 0.0 : acc[0] / acc[1] - cost;
                navs.put(label, navs.get(label) * (1.0 + ret));
            }
            dates.add(e.getKey());
            raw.add(Map.copyOf(navs));
            Map<String, Double> snapshot = new LinkedHashMap<>();
            navs.forEach((k, v) -> snapshot.put(k, round(v, 4)));
            rounded.add(new NavPoint(e.getKey(), snapshot));
        }
        return new GroupNavSeries(dates, raw, rounded);
    }

    // ── 分组统计 ─────────────────────────────────────────────────────────

    /**
     * 分组统计（_calc_group_stats）：年化/最大回撤/周期收益夏普（年化系数随调仓频率）。
     * 输入为<b>未舍入</b>净值序列（factor.py 同口径——舍入只在 FactorResult 装配）。
     */
    private static List<GroupStat> calcGroupStats(List<Map<String, Double>> groupNav,
                                                  LocalDate start, LocalDate end, String rebalance) {
        if (groupNav.isEmpty()) {
            return List.of();
        }
        List<String> labels = new ArrayList<>(groupNav.get(0).keySet());
        labels.sort((a, b) -> groupSortKey(a) - groupSortKey(b));
        long nDays = Math.max(ChronoUnit.DAYS.between(start, end), 1);
        double years = nDays / 365.25;
        double ann = switch (rebalance) {
            case "weekly" -> 52;
            case "monthly" -> 12;
            default -> 252;
        };

        List<GroupStat> stats = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            String label = labels.get(i);
            double[] arr = new double[groupNav.size()];
            for (int k = 0; k < arr.length; k++) {
                arr[k] = groupNav.get(k).get(label);
            }
            double last = arr[arr.length - 1];
            double totalReturn = last - 1.0;
            double annualReturn = last > 0 ? Math.pow(last, 1 / Math.max(years, 0.01)) - 1 : 0.0;

            // 最大回撤：peak = max(历史峰, 1.0)
            double peak = 1.0;
            double maxDd = Double.POSITIVE_INFINITY;
            for (double v : arr) {
                peak = Math.max(peak, v);
                maxDd = Math.min(maxDd, (v - peak) / peak);
            }

            // 周期收益：nav[t]/nav[t-1] − 1，仅保留 prev > 0 样本
            double sum = 0;
            int wins = 0;
            int n = 0;
            double[] rets = new double[arr.length];
            for (int k = 1; k < arr.length; k++) {
                if (arr[k - 1] > 0) {
                    double ret = arr[k] / arr[k - 1] - 1.0;
                    sum += ret;
                    rets[n++] = ret;
                    wins += ret > 0 ? 1 : 0;
                }
            }
            double sharpe = 0.0;
            double winRate = 0.0;
            if (n > 0) {
                double mean = sum / n;
                // 样本标准差（ddof=1，与 engine 的 Sharpe 口径一致——TSP factor.py
                // L1234-1239；单样本 NaN → 守卫落 0）
                double[] sample = Arrays.copyOf(rets, n);
                double std = NumericCompat.stdSample(sample);
                sharpe = std > 0 ? mean / std * Math.sqrt(ann) : 0.0;
                winRate = wins / (double) n;
            }
            stats.add(new GroupStat(i + 1, label, round(totalReturn, 4), round(annualReturn, 4),
                    round(maxDd, 4), round(sharpe, 2), round(winRate, 4)));
        }
        return stats;
    }

    // ── 换手率 ───────────────────────────────────────────────────────────

    /** 换手率（_calc_turnover）：最高组逐日归一权重与前一日的平均绝对变动×0.5。 */
    private static Double calcTurnover(FactorMatrix matrix, Groups groups, double[] nextReturn,
                                       EvalConfig config) {
        boolean factorWeight = "factor_weight".equals(config.weight());
        // 最高组 = eligible 行中标签序最大者
        String topGroup = null;
        for (int i = 0; i < groups.rows().size(); i++) {
            int row = groups.rows().get(i);
            if (Double.isNaN(nextReturn[row])) {
                continue;
            }
            String label = groups.group()[row];
            if (topGroup == null || groupSortKey(label) > groupSortKey(topGroup)) {
                topGroup = label;
            }
        }
        if (topGroup == null) {
            return null;
        }
        TreeMap<LocalDate, Map<String, double[]>> byDate = new TreeMap<>();
        for (int i = 0; i < groups.rows().size(); i++) {
            int row = groups.rows().get(i);
            if (!groups.group()[row].equals(topGroup) || Double.isNaN(nextReturn[row])) {
                continue;
            }
            double w = rawWeight(groups, row, factorWeight);
            byDate.computeIfAbsent(matrix.date(row), d -> new LinkedHashMap<>())
                    .computeIfAbsent(matrix.symbol(row), s -> new double[2]);
            byDate.get(matrix.date(row)).get(matrix.symbol(row))[0] += w;
        }
        if (byDate.isEmpty()) {
            return null;
        }
        // 归一化（Σ raw / date）→ 逐相邻日 0.5×Σ|Δw|
        List<Map<String, Double>> weights = new ArrayList<>(byDate.size());
        for (Map<String, double[]> symbols : byDate.values()) {
            double total = 0;
            for (double[] acc : symbols.values()) {
                total += acc[0];
            }
            Map<String, Double> normalized = new LinkedHashMap<>();
            if (total > 0) {
                final double norm = total;
                symbols.forEach((s, acc) -> normalized.put(s, acc[0] / norm));
            }
            weights.add(normalized);
        }
        if (weights.size() < 2) {
            return 0.0;
        }
        double sum = 0;
        for (int k = 1; k < weights.size(); k++) {
            Map<String, Double> prev = weights.get(k - 1);
            Map<String, Double> curr = weights.get(k);
            Set<String> union = new LinkedHashSet<>(prev.keySet());
            union.addAll(curr.keySet());
            double diff = 0;
            for (String s : union) {
                diff += Math.abs(curr.getOrDefault(s, 0.0) - prev.getOrDefault(s, 0.0));
            }
            sum += 0.5 * diff;
        }
        return sum / (weights.size() - 1);
    }

    // ── 多空组合 ─────────────────────────────────────────────────────────

    record LongShort(LongShortStats stats, List<LongShortNavPoint> nav) {
        static final LongShort EMPTY = new LongShort(null, List.of());
    }

    /**
     * 理论多空（_calc_long_short）：做多最高组 + 做空最低组，50/50 两腿扣成本。
     * 消费<b>未舍入</b>分组净值（factor.py 同口径）；输出 nav 仍按装配面 4 位舍入。
     */
    private static LongShort calcLongShort(GroupNavSeries groupNav, EvalConfig config) {
        if (groupNav.raw().isEmpty()) {
            return LongShort.EMPTY;
        }
        List<String> labels = new ArrayList<>(groupNav.raw().get(0).keySet());
        labels.sort((a, b) -> groupSortKey(a) - groupSortKey(b));
        if (labels.size() < 2) {
            return LongShort.EMPTY;
        }
        String top = labels.get(labels.size() - 1);
        String bottom = labels.get(0);
        double cost = roundTripCost(config);

        double prevTop = 1.0;
        double prevBottom = 1.0;
        double[] lsValue = new double[groupNav.raw().size()];
        double[] lsRet = new double[groupNav.raw().size()];
        double value = 1.0;
        for (int k = 0; k < groupNav.raw().size(); k++) {
            double topNav = groupNav.raw().get(k).get(top);
            double botNav = groupNav.raw().get(k).get(bottom);
            double topRet = prevTop > 0 ? topNav / prevTop - 1.0 : 0.0;
            double botRet = prevBottom > 0 ? botNav / prevBottom - 1.0 : 0.0;
            lsRet[k] = (topRet - botRet) / 2.0 - cost;
            value *= (1.0 + lsRet[k]);
            lsValue[k] = value;
            prevTop = topNav;
            prevBottom = botNav;
        }

        // 最大回撤：peak = max(历史峰, 1.0)
        double peak = 1.0;
        double maxDd = Double.POSITIVE_INFINITY;
        for (double v : lsValue) {
            peak = Math.max(peak, v);
            maxDd = Math.min(maxDd, (v - peak) / peak);
        }

        double ann = switch (config.rebalance()) {
            case "weekly" -> 52;
            case "monthly" -> 12;
            default -> 252;
        };
        double[] rets = lsRet;
        double mean = NumericCompat.mean(rets);
        // 样本标准差（ddof=1，与 engine 口径一致——TSP factor.py L1305-1311）
        double std = NumericCompat.stdSample(rets);
        double sharpe = std > IR_EPSILON ? mean / std * Math.sqrt(ann) : 0.0;

        List<LongShortNavPoint> nav = new ArrayList<>(groupNav.raw().size());
        for (int k = 0; k < groupNav.raw().size(); k++) {
            nav.add(new LongShortNavPoint(groupNav.dates().get(k), round(lsValue[k], 4)));
        }
        LongShortStats stats = new LongShortStats(round(lsValue[lsValue.length - 1] - 1.0, 4),
                round(maxDd, 4), round(sharpe, 4), top, bottom,
                "theoretical_factor_spread", false);
        return new LongShort(stats, nav);
    }

    // ── 小工具 ───────────────────────────────────────────────────────────

    private static Double round4OrNull(Double value) {
        return value == null ? null : round(value, 4);
    }

    private static double round(double value, int digits) {
        return NumericCompat.pyRound(value, digits);
    }

    private static double[] nanOf(int length) {
        double[] out = new double[length];
        Arrays.fill(out, Double.NaN);
        return out;
    }

    private static double[] toArray(List<Double> values) {
        double[] out = new double[values.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = values.get(i);
        }
        return out;
    }

    private static List<Double> toList(double[] values) {
        List<Double> out = new ArrayList<>(values.length);
        for (double v : values) {
            out.add(v);
        }
        return out;
    }

    private static double winRate(double[] values) {
        int wins = 0;
        for (double v : values) {
            if (v > 0) {
                wins++;
            }
        }
        return values.length == 0 ? Double.NaN : wins / (double) values.length;
    }
}
