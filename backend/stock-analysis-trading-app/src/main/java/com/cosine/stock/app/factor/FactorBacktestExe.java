package com.cosine.stock.app.factor;

import com.cosine.stock.app.backtest.BacktestJobRegistry;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.backtest.NumericCompat;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.factor.FactorBacktestService;
import com.cosine.stock.domain.factor.FactorMaterializer;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;
import com.cosine.stock.domain.factor.FactorStatsV2;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 因子检验编排（票 M4-07，TSP api/backtest.py factor_run/factor_batch +
 * factor.py run/run_batch 的 app 层镜像）：全历史面板装载
 * （{@link FactorPanelLoader}）→ 热度列注入（票 M4-08 跨票缝——
 * {@link HotnessColumnLoader#inject(FactorMatrix, long)} 先经
 * {@link HotnessDataExe#refresh} 按需拉取（TTL 内零成本）再注入热列，配 key
 * 用户在检验面点亮热度因子；无 key/无历史/失败静默跳过，热度因子走既有 E013
 * 降级；trial 面不接线）→ 引用因子物化（{@link FactorMaterializer}，
 * custom/composite 同一条补算路径）→ {@link FactorBacktestService} 纯计算 →
 * TSP asdict 形状装配（api-contract §2.8 FactorResult/FactorBatchResult）。
 *
 * <p>metrics_v2（run_batch）：naive t / NW HAC t（lag=1，日频 1 日前瞻）/ 双侧
 * p / 批内 BH-FDR q，输入 = 舍入后 IC 序列（factor.py run_batch 同口径）；
 * 单因子失败不中止批次（item error 承载，factor.py 同语义）。
 *
 * <p><b>内存/并发护栏（声明）</b>：面板构建经 {@link Semaphore}(1) 单飞（并发
 * 轰闸下装载串行化）；全市场（symbols 空）分区帽见
 * {@link FactorPanelLoader#FULL_MARKET_MAX_PARTITIONS}。
 *
 * <p><b>区间缺省（声明）</b>：end 缺省 = enriched 最新交易日（本地数据面口径，
 * 与 trial 的 latestDate 惯例一致；TSP 为挂钟 date.today()）；start 缺省 =
 * end − 180 自然日（FACTOR_DEFAULT_DAYS），显式 null = 全历史（_resolve_start
 * model_fields_set 语义）。TSP 的服务器区间护栏（settings.backtest_range_guard）
 * 不移植——本仓进程内引擎无 1.8GB 内存约束前提。
 */
@Component
public class FactorBacktestExe {

    private static final Logger log = LoggerFactory.getLogger(FactorBacktestExe.class);

    /** start 缺省回看自然日数（api/backtest.py FACTOR_DEFAULT_DAYS）。 */
    public static final int FACTOR_DEFAULT_DAYS = 180;

    /** 面板构建单飞（同一时刻至多一次装载——并发 run/batch 轰闸护栏）。 */
    private final Semaphore panelLoadPermits = new Semaphore(1);

    private final FactorPanelLoader panelLoader;
    private final FactorRegistry registry;
    private final HotnessColumnLoader hotnessColumns;
    private final UserContextResolver users;
    private final BacktestJobRegistry.RevisionSource revisionSource;

    public FactorBacktestExe(FactorPanelLoader panelLoader, FactorRegistry registry,
                             HotnessColumnLoader hotnessColumns, UserContextResolver users,
                             BacktestJobRegistry.RevisionSource revisionSource) {
        this.panelLoader = panelLoader;
        this.registry = registry;
        this.hotnessColumns = hotnessColumns;
        this.users = users;
        this.revisionSource = revisionSource;
    }

    /** daily_data_revisions 响应戳（B 组 #14 世代来源；未启用 → 空表）。 */
    private Map<String, String> dailyDataRevisions() {
        return revisionSource == null ? Map.of() : revisionSource.revisions();
    }

    /** 单因子检验 → FactorResult 形状（error 字段承载业务失败，恒 200 形状）。 */
    public Map<String, Object> run(String factorName, Set<String> symbols,
                                   LocalDate start, LocalDate end, boolean startExplicitNull,
                                   int nGroups, String rebalance, String weight,
                                   Double feesPct, Double slippageBps, String assetType,
                                   Double commissionPct, Double stampTaxPct) {
        long t0 = System.nanoTime();
        String runId = newRunId();
        Range range = resolveRange(start, startExplicitNull, end,
                assetType == null ? "stock" : assetType);
        FactorBacktestService.EvalConfig config = new FactorBacktestService.EvalConfig(
                factorName, symbols == null ? null : List.copyOf(symbols), range.start(), range.end(),
                nGroups, rebalance, weight,
                feesPct == null ? 0.0002 : feesPct, slippageBps == null ? 5.0 : slippageBps,
                assetType == null ? "stock" : assetType, commissionPct, stampTaxPct);

        long userId = users.currentUserId();
        FactorMatrix matrix = loadPanel(userId, symbols, range.end(),
                assetType == null ? "stock" : assetType);
        if (matrix.rowCount() == 0) {
            return runPayload(runId, config, FactorBacktestService.FactorEvalResult
                    .error("无数据, 请检查日期范围或先运行盘后管道"), elapsedMs(t0));
        }
        matrix = FactorMaterializer.materialize(matrix, List.of(factorName), registry);
        double[] factorValues = matrix.column(factorName);
        if (factorValues == null) {
            return runPayload(runId, config, FactorBacktestService.FactorEvalResult.error(
                    "因子列 '" + factorName + "' 不存在于 enriched 数据中, 且无法从基础行情计算"),
                    elapsedMs(t0));
        }
        FactorBacktestService.FactorEvalResult result = FactorBacktestService.evaluate(matrix,
                factorValues, config, panelLoader.tradingDatesUpTo(range.end(),
                        assetType == null ? "stock" : assetType));
        return runPayload(runId, config, result, elapsedMs(t0));
    }

    /** 批量检验 → FactorBatchResult 形状（同面板逐因子评估 + metrics_v2 + BH-FDR）。 */
    public Map<String, Object> batch(List<String> factorNames, Set<String> symbols,
                                     LocalDate start, LocalDate end, boolean startExplicitNull,
                                     int nGroups, String rebalance, String weight,
                                     Double feesPct, Double slippageBps, String assetType,
                                     Double commissionPct, Double stampTaxPct) {
        long t0 = System.nanoTime();
        String runId = newRunId();
        Range range = resolveRange(start, startExplicitNull, end,
                assetType == null ? "stock" : assetType);
        FactorBacktestService.EvalConfig template = new FactorBacktestService.EvalConfig(
                null, symbols == null ? null : List.copyOf(symbols), range.start(), range.end(),
                nGroups, rebalance, weight,
                feesPct == null ? 0.0002 : feesPct, slippageBps == null ? 5.0 : slippageBps,
                assetType == null ? "stock" : assetType, commissionPct, stampTaxPct);

        long userId = users.currentUserId();
        FactorMatrix matrix = loadPanel(userId, symbols, range.end(),
                assetType == null ? "stock" : assetType);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("run_id", runId);
        body.put("config", batchConfigPayload(factorNames, template));
        if (matrix.rowCount() == 0) {
            body.put("results", List.of());
            body.put("elapsed_ms", elapsedMs(t0));
            body.put("n_symbols", 0);
            body.put("n_dates", 0);
            body.put("error", "无数据, 请检查日期范围或先运行盘后管道");
            body.put("daily_data_revisions", dailyDataRevisions());
            return body;
        }

        matrix = FactorMaterializer.materialize(matrix, factorNames, registry);
        List<Map<String, Object>> items = new ArrayList<>();
        int maxSymbols = 0;
        int maxDates = 0;
        List<Double> pValues = new ArrayList<>();
        for (String factorName : factorNames) {
            long itemT0 = System.nanoTime();
            FactorSpec spec = registry.get(factorName);
            FactorBacktestService.EvalConfig config = new FactorBacktestService.EvalConfig(
                    factorName, template.symbols(), template.start(), template.end(),
                    template.nGroups(), template.rebalance(), template.weight(),
                    template.feesPct(), template.slippageBps(), template.assetType(),
                    template.commissionPct(), template.stampTaxPct());
            double[] factorValues = matrix.column(factorName);
            if (spec == null || factorValues == null) {
                items.add(itemPayload(factorName, spec, FactorBacktestService.FactorEvalResult
                        .error("因子列 '" + factorName + "' 不存在于 enriched 数据中, 且无法从基础行情计算"),
                        elapsedMs(itemT0)));
                pValues.add(null);
                continue;
            }
            FactorBacktestService.FactorEvalResult result;
            try {
                result = FactorBacktestService.evaluate(matrix, factorValues, config,
                        panelLoader.tradingDatesUpTo(range.end(),
                                assetType == null ? "stock" : assetType));
            } catch (RuntimeException e) {
                // 单因子失败不能中止整个筛选批次（factor.py 同语义，错误回显 safe()——
                // Python str(exc) 无类名前缀）
                log.error("factor batch item failed: {}", factorName, e);
                result = FactorBacktestService.FactorEvalResult.error(
                        String.valueOf(e.getMessage()));
            }
            items.add(itemPayload(factorName, spec, result, elapsedMs(itemT0)));
            pValues.add(pValueOf(items.get(items.size() - 1)));
            maxSymbols = Math.max(maxSymbols, result.nSymbols());
            maxDates = Math.max(maxDates, result.nDates());
        }

        // 批内 BH-FDR q 值（m = 可检验因子数，error 项 null 透传）
        List<Double> qValues = FactorStatsV2.bhFdrQvalues(pValues);
        for (int i = 0; i < items.size(); i++) {
            items.get(i).put("q_value", qValues.get(i));
        }

        body.put("results", items);
        body.put("elapsed_ms", elapsedMs(t0));
        body.put("n_symbols", maxSymbols);
        body.put("n_dates", maxDates);
        body.put("error", null);
        body.put("daily_data_revisions", dailyDataRevisions());
        return body;
    }

    // ── 装配 ─────────────────────────────────────────────────────────────

    /** FactorResult asdict 形状（键序 = factor.py @dataclass 字段序）。 */
    private Map<String, Object> runPayload(String runId,
                                                  FactorBacktestService.EvalConfig config,
                                                  FactorBacktestService.FactorEvalResult r,
                                                  double elapsedMs) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("run_id", runId);
        body.put("config", configPayload(config.factorName(), config));
        body.put("ic_mean", r.icMean());
        body.put("ic_std", r.icStd());
        body.put("ir", r.ir());
        body.put("ic_win_rate", r.icWinRate());
        body.put("ic_series", icSeriesPayload(r));
        body.put("group_stats", groupStatsPayload(r));
        body.put("group_nav", groupNavPayload(r));
        body.put("long_short_stats", longShortStatsPayload(r));
        body.put("long_short_nav", longShortNavPayload(r));
        body.put("elapsed_ms", elapsedMs);
        body.put("n_symbols", r.nSymbols());
        body.put("n_dates", r.nDates());
        body.put("error", r.error());
        body.put("methodology_version", FactorBacktestService.METHODOLOGY_VERSION);
        body.put("coverage", r.coverage());
        body.put("turnover", r.turnover());
        body.put("long_short_sharpe", r.longShortSharpe());
        body.put("yearly_ic", yearlyIcPayload(r));
        body.put("ic_decay", icDecayPayload(r));
        body.put("regime_stats", List.of());   // 环境管线未接线（TSP 生产 api 层同形：恒空）
        body.put("daily_data_revisions", dailyDataRevisions());   // B 组 #23 响应戳
        return body;
    }

    /** FactorBatchItem asdict 形状（q_value 由批后回填占位 null）。 */
    private static Map<String, Object> itemPayload(String factorName, FactorSpec spec,
                                                   FactorBacktestService.FactorEvalResult r,
                                                   double elapsedMs) {
        double[] rounded = r.roundedIcs();
        Double tNaive = rounded.length == 0 ? null : FactorStatsV2.naiveT(rounded);
        FactorStatsV2.NewyWest nw = FactorStatsV2.neweyWestT(rounded, 1);
        // 显式 if：嵌套三元 `nw != null ? double : (… : null)` 的外层按 JLS 15.25
        // 推断为 primitive double——null 分支遭拆箱，样本不足因子（nw/tNaive 均
        // null）在 auto 全量批量首跑即 NPE（CI run#65 实证）
        Double pValue = null;
        if (nw != null) {
            pValue = FactorStatsV2.normalTwoSidedP(nw.tStat());
        } else if (tNaive != null) {
            pValue = FactorStatsV2.normalTwoSidedP(tNaive);
        }

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("factor_name", factorName);
        item.put("label", spec == null ? factorName : spec.label());
        item.put("group", spec == null ? "" : spec.group());
        item.put("ic_mean", r.icMean());
        item.put("ir", r.ir());
        item.put("ic_win_rate", r.icWinRate());
        item.put("long_short_return", r.longShortStats() == null ? null : r.longShortStats().totalReturn());
        item.put("long_short_max_drawdown", r.longShortStats() == null ? null : r.longShortStats().maxDrawdown());
        item.put("n_symbols", r.nSymbols());
        item.put("n_dates", r.nDates());
        item.put("elapsed_ms", elapsedMs);
        item.put("error", r.error());
        item.put("methodology_version", FactorBacktestService.METHODOLOGY_VERSION);
        item.put("coverage", r.coverage());
        item.put("turnover", r.turnover());
        item.put("long_short_sharpe", r.longShortSharpe());
        item.put("yearly_ic", yearlyIcPayload(r));
        item.put("ic_decay", icDecayPayload(r));
        item.put("regime_stats", List.of());
        item.put("t_naive", tNaive);
        item.put("t_newey_west", nw == null ? null : nw.tStat());
        item.put("nw_lag", nw == null ? null : 1);
        item.put("p_value", pValue);
        item.put("q_value", null);   // BH-FDR 批后回填
        return item;
    }

    /** metrics_v2 p 值复算（q 回填用——payload 已装配后再取）。 */
    private static Double pValueOf(Map<String, Object> item) {
        Object p = item.get("p_value");
        return p instanceof Double d ? d : null;
    }

    private static Map<String, Object> configPayload(String factorName,
                                                     FactorBacktestService.EvalConfig c) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("factor_name", factorName);
        config.put("symbols", c.symbols());
        config.put("start", c.start().toString());
        config.put("end", c.end().toString());
        config.put("n_groups", c.nGroups());
        config.put("rebalance", c.rebalance());
        config.put("weight", c.weight());
        config.put("fees_pct", c.feesPct());
        config.put("commission_pct", c.commissionPct());
        config.put("stamp_tax_pct", c.stampTaxPct());
        config.put("slippage_bps", c.slippageBps());
        config.put("asset_type", c.assetType());
        return config;
    }

    private static Map<String, Object> batchConfigPayload(List<String> factorNames,
                                                          FactorBacktestService.EvalConfig c) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("factor_names", factorNames);
        Map<String, Object> rest = configPayload(null, c);
        rest.remove("factor_name");
        config.putAll(rest);
        return config;
    }

    private static List<Map<String, Object>> icSeriesPayload(FactorBacktestService.FactorEvalResult r) {
        List<Map<String, Object>> out = new ArrayList<>(r.icSeries().size());
        for (var point : r.icSeries()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", point.date().toString());
            row.put("ic", NumericCompat.pyRound(point.ic(), 4));
            out.add(row);
        }
        return out;
    }

    private static List<Map<String, Object>> groupStatsPayload(FactorBacktestService.FactorEvalResult r) {
        List<Map<String, Object>> out = new ArrayList<>(r.groupStats().size());
        for (var s : r.groupStats()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("group", s.group());
            row.put("label", s.label());
            row.put("total_return", s.totalReturn());
            row.put("annual_return", s.annualReturn());
            row.put("max_drawdown", s.maxDrawdown());
            row.put("sharpe", s.sharpe());
            row.put("win_rate", s.winRate());
            out.add(row);
        }
        return out;
    }

    private static List<Map<String, Object>> groupNavPayload(FactorBacktestService.FactorEvalResult r) {
        List<Map<String, Object>> out = new ArrayList<>(r.groupNav().size());
        for (var point : r.groupNav()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", point.date().toString());
            row.putAll(point.groups());
            out.add(row);
        }
        return out;
    }

    private static Map<String, Object> longShortStatsPayload(FactorBacktestService.FactorEvalResult r) {
        var s = r.longShortStats();
        Map<String, Object> stats = new LinkedHashMap<>();
        if (s != null) {
            stats.put("total_return", s.totalReturn());
            stats.put("max_drawdown", s.maxDrawdown());
            stats.put("sharpe", s.sharpe());
            stats.put("top_group", s.topGroup());
            stats.put("bottom_group", s.bottomGroup());
            stats.put("portfolio_type", s.portfolioType());
            stats.put("executable_short", s.executableShort());
        }
        return stats;
    }

    private static List<Map<String, Object>> longShortNavPayload(FactorBacktestService.FactorEvalResult r) {
        List<Map<String, Object>> out = new ArrayList<>(r.longShortNav().size());
        for (var point : r.longShortNav()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", point.date().toString());
            row.put("value", point.value());
            out.add(row);
        }
        return out;
    }

    private static List<Map<String, Object>> yearlyIcPayload(FactorBacktestService.FactorEvalResult r) {
        List<Map<String, Object>> out = new ArrayList<>(r.yearlyIc().size());
        for (var y : r.yearlyIc()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("year", y.year());
            row.put("ic_mean", y.icMean());
            row.put("ir", y.ir());
            row.put("win_rate", y.winRate());
            row.put("n_dates", y.nDates());
            out.add(row);
        }
        return out;
    }

    private static List<Map<String, Object>> icDecayPayload(FactorBacktestService.FactorEvalResult r) {
        List<Map<String, Object>> out = new ArrayList<>(r.icDecay().size());
        for (var d : r.icDecay()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("horizon", d.horizon());
            row.put("ic_mean", d.icMean());
            row.put("n_dates", d.nDates());
            out.add(row);
        }
        return out;
    }

    // ── 小工具 ───────────────────────────────────────────────────────────

    private record Range(LocalDate start, LocalDate end) {
    }

    private Range resolveRange(LocalDate start, boolean startExplicitNull, LocalDate end,
                               String assetType) {
        // end 缺省按资产面日历（§三十九：etf 面独立分区——不再错拿个股面最新日）
        LocalDate resolvedEnd = end != null ? end
                // TSP fbf9c8b76：A 股日期缺省用北京时间今日（UTC 容器 LocalDate.now() 差一天）
                : Optional.ofNullable(panelLoader.latestDate(assetType)).orElse(MarketSessions.cnToday());
        LocalDate resolvedStart;
        if (startExplicitNull) {
            resolvedStart = LocalDate.of(1900, 1, 1);   // 显式 null = 全历史（_resolve_start）
        } else if (start != null) {
            resolvedStart = start;
        } else {
            resolvedStart = resolvedEnd.minusDays(FACTOR_DEFAULT_DAYS);
        }
        return new Range(resolvedStart, resolvedEnd);
    }

    private FactorMatrix loadPanel(long userId, Set<String> symbols, LocalDate end,
                                   String assetType) {
        panelLoadPermits.acquireUninterruptibly();   // 面板构建单飞（并发轰闸护栏）
        FactorMatrix matrix;
        try {
            // 资产面路由（§三十九）：etf → kline_etf_enriched（此前静默个股面板——
            // 校验在而路由缺的静默错数据）
            matrix = panelLoader.loadFullHistory(symbols == null ? Set.of() : symbols, end,
                    assetType);
        } finally {
            panelLoadPermits.release();
        }
        // 热度列注入（票 M4-08 跨票缝）：refresh(TTL 内零成本) + 累积表列注入；
        // 无 key/无历史/失败静默跳过（在许可外执行——refresh 可能承担冷拉取延迟），
        // 热度因子走既有 E013 降级
        try {
            matrix = hotnessColumns.inject(matrix, userId);
        } catch (RuntimeException e) {
            log.info("heat column inject skipped: {}", e.getMessage());
        }
        return matrix;
    }

    private static String newRunId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static double elapsedMs(long t0) {
        return NumericCompat.pyRound((System.nanoTime() - t0) / 1_000_000.0, 1);
    }
}
