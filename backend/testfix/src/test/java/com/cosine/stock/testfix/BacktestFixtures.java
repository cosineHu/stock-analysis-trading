package com.cosine.stock.testfix;

import com.cosine.stock.domain.backtest.BacktestPanel;
import com.cosine.stock.domain.backtest.LimitLockFlags;
import com.cosine.stock.domain.backtest.SimResult;
import com.cosine.stock.domain.backtest.SimStats;
import com.cosine.stock.domain.backtest.TradeRecord;
import org.apache.avro.generic.GenericRecord;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回测 golden fixture 装载（M4 票01，scripts/testfix/generate_backtest_fixtures.py 产出）。
 *
 * <p>布局：
 * <pre>
 * fixtures/backtest/panel/part.parquet         合成长面板（10 标的 × 250 交易日 + 锁标志 + 双通道信号）
 * fixtures/backtest/cases.parquet              撮合案例（路径 × 费用/口径/风控组合）
 * fixtures/backtest/expected/&lt;case&gt;/…          TSP Python 引擎真跑产出（trades/曲线/per-symbol/stats）
 * </pre>
 *
 * <p>stats.parquet 为 stats dict 的扁平化单行表：键口径与 Python 侧 flatten 一致
 * （execution.* / market_matrix_shape.N / return_distribution.N.field；剔除了非确定的
 * statistics_ms 与 market_matrix_bytes）。Java 侧按同一全键集产出 actual（缺失字段
 * 记 null，参与 NaN≡null 等价），GoldenCompare 以期望 schema 为发现基准。
 */
final class BacktestFixtures {

    /** stats 扁平化全键集（按路径；与 generate_backtest_fixtures.py 逐键一致）。 */
    private static final List<String> STRING_KEYS = List.of("mode", "full_kind", "error");
    private static final List<String> INT_KEYS = List.of(
            "n_candidates", "n_trades", "n_days", "pending_exit_positions");
    private static final List<String> DOUBLE_KEYS = List.of(
            "avg_daily_candidates", "avg_return", "median_return", "win_rate",
            "profit_factor", "best", "worst", "avg_duration", "total_return",
            "annual_return", "max_drawdown", "sharpe", "sortino", "calmar",
            "avg_pnl", "avg_win", "avg_loss", "median_pnl", "avg_holding_days",
            "final_equity", "initial_capital", "avg_exposure", "max_exposure",
            "mc_maxdd_p50", "mc_maxdd_p95");
    private static final List<String> PORTFOLIO_EXECUTION_KEYS = List.of(
            "buy_invalid_price", "buy_suspended", "buy_limit_up", "buy_no_slot", "buy_cash",
            "buy_lot_size", "buy_same_day_reentry", "buy_exposure", "buy_score_filter",
            "sell_invalid_price", "sell_suspended", "sell_limit_down", "pending_exit");
    private static final List<String> INDEPENDENT_EXECUTION_KEYS = List.of(
            "buy_invalid_price", "buy_suspended", "buy_limit_up", "buy_score_filter",
            "buy_no_next_bar", "sell_invalid_price", "sell_suspended", "sell_limit_down",
            "sell_no_future", "pending_exit");

    /** 撮合案例（cases.parquet 一行一案例）。 */
    record CaseSpec(String caseId, String path, String matching, String entryFill,
                    String exitFill, Double feesPct, Double commissionPct, Double stampTaxPct,
                    double slippageBps, Double stopLossPct, Double takeProfitPct,
                    Double trailingStopPct, Double ttpActivatePct, Double ttpDrawdownPct,
                    Integer maxHoldDays, int maxPositions, double maxExposurePct,
                    Double scoreMin, Double scoreMax, double initialCapital,
                    String positionSizing, int rawCandidates) {
    }

    private BacktestFixtures() {
    }

    private static Path backtestRoot() {
        return Fixtures.root().resolve("backtest");
    }

    private static Path caseDir(String caseId) {
        return backtestRoot().resolve("expected").resolve(caseId);
    }

    static List<CaseSpec> cases() {
        List<CaseSpec> cases = new ArrayList<>();
        for (GenericRecord rec : Fixtures.readAll(backtestRoot().resolve("cases.parquet"))) {
            cases.add(new CaseSpec(
                    text(rec, "case_id"),
                    text(rec, "path"),
                    text(rec, "matching"),
                    text(rec, "entry_fill"),
                    text(rec, "exit_fill"),
                    number(rec, "fees_pct"),
                    number(rec, "commission_pct"),
                    number(rec, "stamp_tax_pct"),
                    number(rec, "slippage_bps").doubleValue(),
                    number(rec, "stop_loss_pct"),
                    number(rec, "take_profit_pct"),
                    number(rec, "trailing_stop_pct"),
                    number(rec, "ttp_activate_pct"),
                    number(rec, "ttp_drawdown_pct"),
                    intOrNull(rec, "max_hold_days"),
                    number(rec, "max_positions").intValue(),
                    number(rec, "max_exposure_pct").doubleValue(),
                    number(rec, "score_min"),
                    number(rec, "score_max"),
                    number(rec, "initial_capital").doubleValue(),
                    text(rec, "position_sizing"),
                    number(rec, "raw_candidates").intValue()));
        }
        return cases;
    }

    /** 长表面板原始行（合成面板全列；锁标志等价断言与双形态装配共用）。 */
    record PanelRow(String symbol, LocalDate date, Double open, Double high, Double low,
                    Double close, Double volume, Double score, String name,
                    boolean fixtureLimitUp, boolean fixtureLimitDown,
                    boolean entry, boolean exit) {
    }

    /** 合成面板全量行（parquet 顺序，逐行读出）。 */
    static List<PanelRow> panelRows() {
        List<PanelRow> rows = new ArrayList<>();
        for (GenericRecord rec : Fixtures.readAll(backtestRoot().resolve("panel/part.parquet"))) {
            rows.add(new PanelRow(
                    text(rec, "symbol"),
                    LocalDate.parse(text(rec, "date")),
                    number(rec, "open"),
                    number(rec, "high"),
                    number(rec, "low"),
                    number(rec, "close"),
                    number(rec, "volume"),
                    number(rec, "score"),
                    text(rec, "name"),
                    (Boolean) value(rec, "signal_limit_up"),
                    (Boolean) value(rec, "signal_limit_down"),
                    (Boolean) value(rec, "signal_buy"),
                    (Boolean) value(rec, "signal_sell")));
        }
        return rows;
    }

    /** 长表面板 → domain BacktestPanel（含 signal_buy/sell 双通道信号参考列）。 */
    static BacktestPanel panel() {
        return assemblePanel(panelRows(), null);
    }

    /**
     * 同一面板，但涨跌停锁标志改为 {@link LimitLockFlags#compute} 现算（票 02 等价断言：
     * 引擎可见行为应与 fixture 携带锁标志逐笔等价——对照 BacktestGoldenTest 四案例）。
     */
    static BacktestPanel panelWithComputedLockFlags() {
        List<PanelRow> rows = panelRows();
        double[] closes = rows.stream().mapToDouble(r -> r.close() == null ? Double.NaN : r.close())
                .toArray();
        LimitLockFlags computed = LimitLockFlags.compute(
                rows.stream().map(PanelRow::symbol).toList(),
                rows.stream().map(PanelRow::date).toList(),
                closes,
                rows.stream().map(PanelRow::name).toList());
        return assemblePanel(rows, computed);
    }

    /** flags 为 null 时用 fixture 携带标志，否则用现算结果。 */
    private static BacktestPanel assemblePanel(List<PanelRow> rows, LimitLockFlags flags) {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        boolean[] signalBuy = new boolean[rows.size()];
        boolean[] signalSell = new boolean[rows.size()];
        for (int row = 0; row < rows.size(); row++) {
            PanelRow r = rows.get(row);
            builder.addRow(
                    r.symbol(),
                    r.date(),
                    r.open(),
                    r.high(),
                    r.low(),
                    r.close(),
                    r.volume(),
                    r.score(),
                    r.name(),
                    flags != null ? flags.limitUp()[row] : r.fixtureLimitUp(),
                    flags != null ? flags.limitDown()[row] : r.fixtureLimitDown(),
                    r.entry(),
                    r.exit());
            signalBuy[row] = r.entry();
            signalSell[row] = r.exit();
        }
        builder.entrySignalColumn("signal_buy", signalBuy);
        builder.exitSignalColumn("signal_sell", signalSell);
        return builder.build();
    }

    static GoldenTable expectedTrades(String caseId) {
        GoldenTable.Builder builder = GoldenTable.builder(
                "seq", "symbol", "name", "entry_date", "exit_date", "entry_price", "exit_price",
                "pnl_pct", "duration", "exit_reason", "shares", "lots", "position_pct",
                "entry_value", "exit_value", "pnl_amount", "entry_score", "entry_signal_date",
                "exit_signal_date", "blocked_exit_days", "entry_signal_id", "exit_signal_id");
        for (GenericRecord rec : Fixtures.readAll(caseDir(caseId).resolve("trades.parquet"))) {
            String key = String.format("%04d", ((Number) value(rec, "seq")).intValue());
            builder.row(key,
                    number(rec, "seq"),
                    text(rec, "symbol"),
                    text(rec, "name"),
                    text(rec, "entry_date"),
                    text(rec, "exit_date"),
                    number(rec, "entry_price"),
                    number(rec, "exit_price"),
                    number(rec, "pnl_pct"),
                    number(rec, "duration"),
                    text(rec, "exit_reason"),
                    number(rec, "shares"),
                    number(rec, "lots"),
                    number(rec, "position_pct"),
                    number(rec, "entry_value"),
                    number(rec, "exit_value"),
                    number(rec, "pnl_amount"),
                    number(rec, "entry_score"),
                    text(rec, "entry_signal_date"),
                    text(rec, "exit_signal_date"),
                    number(rec, "blocked_exit_days"),
                    text(rec, "entry_signal_id"),
                    text(rec, "exit_signal_id"));
        }
        return builder.build();
    }

    static GoldenTable expectedEquityCurve(String caseId) {
        List<GenericRecord> records = Fixtures.readAll(caseDir(caseId).resolve("equity_curve.parquet"));
        GoldenTable.Builder builder = GoldenTable.builder(
                "date", "value", "cash", "positions", "exposure");
        for (GenericRecord rec : records) {
            builder.row(text(rec, "date"),
                    text(rec, "date"),
                    number(rec, "value"),
                    number(rec, "cash"),
                    number(rec, "positions"),
                    number(rec, "exposure"));
        }
        return builder.build();
    }

    static GoldenTable expectedDrawdown(String caseId) {
        GoldenTable.Builder builder = GoldenTable.builder("date", "value");
        for (GenericRecord rec : Fixtures.readAll(caseDir(caseId).resolve("drawdown_curve.parquet"))) {
            builder.row(text(rec, "date"), text(rec, "date"), number(rec, "value"));
        }
        return builder.build();
    }

    static GoldenTable expectedPerSymbol(String caseId) {
        GoldenTable.Builder builder = GoldenTable.builder(
                "symbol", "n_trades", "total_return", "win_rate", "best", "worst");
        for (GenericRecord rec : Fixtures.readAll(caseDir(caseId).resolve("per_symbol.parquet"))) {
            builder.row(text(rec, "symbol"),
                    text(rec, "symbol"),
                    number(rec, "n_trades"),
                    number(rec, "total_return"),
                    number(rec, "win_rate"),
                    number(rec, "best"),
                    number(rec, "worst"));
        }
        return builder.build();
    }

    /** stats 扁平化键全序（与 generate_backtest_fixtures.py flatten_stats 一致）。 */
    static List<String> statsColumns(String path) {
        List<String> columns = new ArrayList<>(STRING_KEYS);
        columns.addAll(INT_KEYS);
        columns.addAll(DOUBLE_KEYS);
        for (String key : executionKeys(path)) {
            columns.add("execution__" + key);
        }
        columns.add("market_matrix_shape__0");
        columns.add("market_matrix_shape__1");
        for (int i = 0; i < 20; i++) {
            columns.add("return_distribution__" + i + "__range");
            columns.add("return_distribution__" + i + "__count");
            columns.add("return_distribution__" + i + "__ratio");
        }
        return columns;
    }

    static List<String> executionKeys(String path) {
        return "portfolio".equals(path) ? PORTFOLIO_EXECUTION_KEYS : INDEPENDENT_EXECUTION_KEYS;
    }

    /** 期望 stats 扁平行（数值统一 Double 参与 GoldenCompare 的数值比对，字符串精确比对）。 */
    static GoldenTable expectedStats(String caseId, String path) {
        List<String> columns = statsColumns(path);
        GoldenTable.Builder builder = GoldenTable.builder(columns);
        Map<String, Object> row = new LinkedHashMap<>();
        for (GenericRecord rec : Fixtures.readAll(caseDir(caseId).resolve("stats.parquet"))) {
            for (String column : columns) {
                Object value = rec.get(column);
                if (value instanceof Number n) {
                    row.put(column, n.doubleValue());
                } else if (value != null) {
                    row.put(column, String.valueOf(value));
                } else {
                    row.put(column, null);
                }
            }
        }
        builder.row("stats", columns.stream().map(row::get).toArray());
        return builder.build();
    }

    // ── actual 侧（Java 引擎输出 → 同构行表） ─────────────────────────

    /** 逐笔交易行表（键 = 序号零填充；列集与期望一致）。 */
    static GoldenTable actualTrades(SimResult result) {
        GoldenTable.Builder builder = GoldenTable.builder(
                "seq", "symbol", "name", "entry_date", "exit_date", "entry_price", "exit_price",
                "pnl_pct", "duration", "exit_reason", "shares", "lots", "position_pct",
                "entry_value", "exit_value", "pnl_amount", "entry_score", "entry_signal_date",
                "exit_signal_date", "blocked_exit_days", "entry_signal_id", "exit_signal_id");
        List<TradeRecord> trades = result.trades();
        for (int seq = 0; seq < trades.size(); seq++) {
            TradeRecord trade = trades.get(seq);
            builder.row(String.format("%04d", seq),
                    (long) seq,
                    trade.symbol(),
                    trade.name(),
                    dateText(trade.entryDate()),
                    dateText(trade.exitDate()),
                    trade.entryPrice(),
                    trade.exitPrice(),
                    trade.pnlPct(),
                    (long) trade.duration(),
                    trade.exitReason(),
                    trade.shares(),
                    trade.lots(),
                    trade.positionPct(),
                    trade.entryValue(),
                    trade.exitValue(),
                    trade.pnlAmount(),
                    trade.entryScore(),
                    dateText(trade.entrySignalDate()),
                    dateText(trade.exitSignalDate()),
                    (long) trade.blockedExitDays(),
                    trade.entrySignalId(),
                    trade.exitSignalId());
        }
        return builder.build();
    }

    /** 净值曲线行表（independent 的 cash/exposure 恒 null，属多余列不参与比对）。 */
    static GoldenTable actualEquityCurve(SimResult result) {
        GoldenTable.Builder builder = GoldenTable.builder(
                "date", "value", "cash", "positions", "exposure");
        for (SimResult.EquityPoint point : result.equityCurve()) {
            builder.row(point.date(),
                    point.date(),
                    point.value(),
                    point.cash(),
                    point.positions() == null ? null : point.positions().longValue(),
                    point.exposure());
        }
        return builder.build();
    }

    static GoldenTable actualDrawdown(SimResult result) {
        GoldenTable.Builder builder = GoldenTable.builder("date", "value");
        for (SimResult.DatedValue point : result.drawdownCurve()) {
            builder.row(point.date(), point.date(), point.value());
        }
        return builder.build();
    }

    static GoldenTable actualPerSymbol(SimResult result) {
        GoldenTable.Builder builder = GoldenTable.builder(
                "symbol", "n_trades", "total_return", "win_rate", "best", "worst");
        for (SimResult.SymbolStats symbol : result.perSymbolStats()) {
            builder.row(symbol.symbol(),
                    symbol.symbol(),
                    symbol.nTrades(),
                    symbol.totalReturn(),
                    symbol.winRate(),
                    symbol.best(),
                    symbol.worst());
        }
        return builder.build();
    }

    /** Java SimStats → 扁平行（键集 = statsColumns(path)，缺失字段记 null 参与 NaN≡null）。 */
    static GoldenTable actualStats(SimResult result, String path) {
        SimStats stats = result.stats();
        List<String> columns = statsColumns(path);
        GoldenTable.Builder builder = GoldenTable.builder(columns);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("mode", stats.mode());
        row.put("full_kind", stats.fullKind());
        row.put("error", stats.error());
        row.put("n_candidates", stats.nCandidates());
        row.put("n_trades", stats.nTrades());
        row.put("n_days", stats.nDays());
        row.put("avg_daily_candidates", stats.avgDailyCandidates());
        row.put("avg_return", stats.avgReturn());
        row.put("median_return", stats.medianReturn());
        row.put("win_rate", stats.winRate());
        row.put("profit_factor", stats.profitFactor());
        row.put("best", stats.best());
        row.put("worst", stats.worst());
        row.put("avg_duration", stats.avgDuration());
        row.put("total_return", stats.totalReturn());
        row.put("annual_return", stats.annualReturn());
        row.put("max_drawdown", stats.maxDrawdown());
        row.put("sharpe", stats.sharpe());
        row.put("sortino", stats.sortino());
        row.put("calmar", stats.calmar());
        row.put("avg_pnl", stats.avgPnl());
        row.put("avg_win", stats.avgWin());
        row.put("avg_loss", stats.avgLoss());
        row.put("median_pnl", stats.medianPnl());
        row.put("avg_holding_days", stats.avgHoldingDays());
        row.put("final_equity", stats.finalEquity());
        row.put("initial_capital", stats.initialCapital());
        row.put("avg_exposure", stats.avgExposure());
        row.put("max_exposure", stats.maxExposure());
        row.put("mc_maxdd_p50", stats.mcMaxddP50());
        row.put("mc_maxdd_p95", stats.mcMaxddP95());
        row.put("pending_exit_positions", stats.pendingExitPositions());
        for (String key : executionKeys(path)) {
            Long value = stats.execution() == null ? null : stats.execution().get(key);
            row.put("execution__" + key, value);
        }
        List<Integer> shape = stats.marketMatrixShape();
        row.put("market_matrix_shape__0", shape == null ? null : shape.get(0).longValue());
        row.put("market_matrix_shape__1", shape == null ? null : shape.get(1).longValue());
        List<SimStats.ReturnBin> distribution = stats.returnDistribution();
        for (int i = 0; i < 20; i++) {
            SimStats.ReturnBin bin = distribution == null ? null : distribution.get(i);
            row.put("return_distribution__" + i + "__range", bin == null ? null : bin.range());
            row.put("return_distribution__" + i + "__count", bin == null ? null : bin.count());
            row.put("return_distribution__" + i + "__ratio", bin == null ? null : bin.ratio());
        }
        builder.row("stats", columns.stream().map(row::get).toArray());
        return builder.build();
    }

    private static String dateText(java.time.LocalDate date) {
        return date == null ? null : date.toString();
    }

    private static String text(GenericRecord rec, String column) {
        Object value = value(rec, column);
        return value == null ? null : String.valueOf(value);
    }

    private static Double number(GenericRecord rec, String column) {
        Object value = value(rec, column);
        return value instanceof Number n ? n.doubleValue() : null;
    }

    /** 缺失列返回 null（independent 曲线无 cash/exposure 列，avro schema 随文件而异）。 */
    private static Object value(GenericRecord rec, String column) {
        return rec.getSchema().getField(column) == null ? null : rec.get(column);
    }

    private static Integer intOrNull(GenericRecord rec, String column) {
        Object value = rec.get(column);
        return value instanceof Number n ? n.intValue() : null;
    }
}
