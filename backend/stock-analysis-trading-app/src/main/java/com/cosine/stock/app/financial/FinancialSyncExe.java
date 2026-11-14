package com.cosine.stock.app.financial;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.Sleeper;
import com.cosine.stock.infrastructure.storage.financial.FinancialTableStore;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 财务表同步（FIN-501；上游 services/financial_sync.py + plugins/fuyao/provider.py
 * 的 financial 面直移）。数据源=扶摇财务四端点（三大报表 + indicators 指标），
 * 密钥走 {@link FuyaoKeyResolver} 用户链（手动触发的按需取数，§边界口径）。
 *
 * <p>上游语义逐条对齐：
 * <ul>
 * <li>历史累积同步（{@code _sync_history_table_for_symbols}）：已有表按 (symbol,
 * period_end) 合并——存量标的只拉最新期、新标的补 8 期全量历史（约 2 年季报）；
 * 直接 latest_only 全量覆盖会把历史各期冲掉，财务因子永远单期快照（上游注释原话）。</li>
 * <li>metrics 指标链（{@code _financial_metrics}）：恒单期——先用利润表 limit=1
 * 反查每股最新披露期，再按 report（yyyy-N）查指标 abilities，bps 由估值快照
 * pb_mrq 与行情快照同源相除推导（接口失败只丢 bps 列，不致命）。</li>
 * <li>shares：扶摇无股本接口，恒空转（已有存量靠合并写入保留——本实现不写即保留）。</li>
 * <li>节流：单标的 120ms（实测 200+ 连发未触发限频）；估值/行情快照批 100 只。</li>
 * </ul>
 *
 * <p>调度：手动触发（POST /api/financials/sync/{table}）后台虚拟线程执行，
 * 单飞 {@link #isSyncing()} 供 status 面防重复点击；上游 auto_schedule=False 同口径，
 * 不做自动调度。key 在触发线程解析、只以字符串传给后台——虚拟线程无
 * SecurityContext，不桥接。
 */
@Component
public class FinancialSyncExe {

    private static final Logger log = LoggerFactory.getLogger(FinancialSyncExe.class);

    /** 上游 provider.py:65 单标的请求节流（实测不触发 4001 限频）。 */
    static final long INTERVAL_MS = 120;
    /** 上游 provider.py:66 财务首装全量历史：最近 8 期季报（约 2 年）。 */
    static final int HISTORY_PERIODS = 8;
    /** 上游 provider.py:67 估值/行情快照端点单次上限 100 只。 */
    static final int SNAPSHOT_BATCH = 100;
    /** 扶摇 *ms 为北京时间零点，+8h 后按 UTC 解析即得交易日（provider.py:59）。 */
    static final long SH_MS = 28_800_000L;

    /** 项目财务表名 → 扶摇报表端点名（provider.py:69 _STATEMENT_ENDPOINTS）。 */
    static final Map<String, String> STATEMENT_ENDPOINTS =
            Map.of("income", "income-statements",
                    "balance_sheet", "balance-sheets",
                    "cash_flow", "cash-flow-statements");

    /** 上游 _INCOME_FIELD_MAP（扶摇原生字段 → canonical）。 */
    static final Map<String, String> INCOME_FIELD_MAP = Map.ofEntries(
            Map.entry("operating_income", "revenue"),
            Map.entry("operating_costs", "operating_cost"),
            Map.entry("sales_fee", "selling_expense"),
            Map.entry("manage_fee", "admin_expense"),
            Map.entry("research_and_development_expenses", "rd_expense"),
            Map.entry("operating_profit", "operating_profit"),
            Map.entry("interest_expenses", "financial_expense"),
            Map.entry("profit_total", "total_profit"),
            Map.entry("income_tax_expense", "income_tax"),
            Map.entry("net_profit", "net_income"),
            Map.entry("parent_holder_net_profit", "net_income_attributable"),
            Map.entry("basic_eps", "basic_eps"));

    /** 上游 _BALANCE_FIELD_MAP。 */
    static final Map<String, String> BALANCE_FIELD_MAP = Map.ofEntries(
            Map.entry("assets_total", "total_assets"),
            Map.entry("total_current_assets", "total_current_assets"),
            Map.entry("non_current_nets_total", "total_non_current_assets"),
            Map.entry("cash", "cash_and_equivalents"),
            Map.entry("accounts_receivable", "accounts_receivable"),
            Map.entry("total_debt", "total_liabilities"),
            Map.entry("holder_equity_total", "total_equity"));

    /** 上游 _CASHFLOW_FIELD_MAP。 */
    static final Map<String, String> CASHFLOW_FIELD_MAP = Map.ofEntries(
            Map.entry("act_cash_flow_net", "net_operating_cash_flow"),
            Map.entry("invest_cash_flow_net", "net_investing_cash_flow"),
            Map.entry("financing_cash_flow_net", "net_financing_cash_flow"),
            Map.entry("pay_fixed_assets_etc_cash", "capex"),
            Map.entry("cash_equivalents_net_addition", "net_cash_change"));

    /** 上游 _METRICS_FIELD_MAP：官方指标 index_id → canonical（以实测为准）。 */
    static final Map<String, String> METRICS_FIELD_MAP = Map.ofEntries(
            Map.entry("index_weighted_avg_roe", "roe"),
            Map.entry("total_assets_net_ratio", "roa"),
            Map.entry("sale_gross_margin", "gross_margin"),
            Map.entry("sale_net_interest_ratio", "net_margin"),
            Map.entry("assets_debt_ratio", "debt_to_asset_ratio"),
            Map.entry("calculate_operating_income_yoy_growth_ratio", "revenue_yoy"),
            Map.entry("calculate_parent_holder_net_profit_yoy_growth_ratio", "net_income_yoy"),
            Map.entry("operating_cash_flow_net_divide_income", "operating_cash_to_revenue"),
            Map.entry("inventory_turnover_ratio", "inventory_turnover"));

    /** 触发结果（上游 FinancialScheduler.trigger 的 {started, reason?} 面）。 */
    public record TriggerResult(boolean started, String reason) {
    }

    private final FuyaoClient fuyao;
    private final FinancialTableStore store;
    private final ParquetInstrumentsRepository instruments;
    private final FuyaoKeyResolver fuyaoKeys;
    private final Sleeper sleeper;
    private final AtomicBoolean syncing = new AtomicBoolean(false);

    @Autowired
    public FinancialSyncExe(FuyaoClient fuyao, FinancialTableStore store,
                            ParquetInstrumentsRepository instruments, FuyaoKeyResolver fuyaoKeys) {
        this(fuyao, store, instruments, fuyaoKeys, Sleeper.threadSleep());
    }

    /** 测试装配面：显式 sleeper（跨包测试需 public）。 */
    public FinancialSyncExe(FuyaoClient fuyao, FinancialTableStore store,
                            ParquetInstrumentsRepository instruments, FuyaoKeyResolver fuyaoKeys,
                            Sleeper sleeper) {
        this.fuyao = fuyao;
        this.store = store;
        this.instruments = instruments;
        this.fuyaoKeys = fuyaoKeys;
        this.sleeper = sleeper;
    }    /** 服务端是否正在同步（status 面防重复点击 + 刷新后仍反映服务端状态）。 */
    public boolean isSyncing() {
        return syncing.get();
    }

    /**
     * 手动触发（上游 fs.trigger 同语义）。key 在<b>调用线程</b>解析（Controller 请求
     * 线程 SecurityContext 在位），后台虚拟线程只消费已解析的 key 字符串。
     * 返回 started=false + reason 时同步未启动（单飞冲突/无 key/无标的）。
     */
    public TriggerResult trigger(String table) {
        List<String> tables = table == null || "all".equals(table)
                ? FinancialTableStore.TABLES : List.of(table);
        if (!syncing.compareAndSet(false, true)) {
            return new TriggerResult(false, "已有同步在跑");
        }
        FuyaoKeyResolver.ResolvedKey key = fuyaoKeys.resolveForCurrentUser();
        if (!key.available()) {
            syncing.set(false);
            return new TriggerResult(false, "fuyao API Key 未配置");
        }
        List<String> symbols = universe();
        if (symbols.isEmpty()) {
            syncing.set(false);
            return new TriggerResult(false, "无标的清单（instruments 为空）");
        }
        Thread.startVirtualThread(() -> {
            try {
                for (String t : tables) {
                    int rows = syncTable(t, key.key(), symbols);
                    log.info("financial sync {}: {} rows", t, rows);
                }
            } catch (RuntimeException e) {
                log.warn("financial sync failed: {}", e.toString());
            } finally {
                syncing.set(false);
            }
        });
        return new TriggerResult(true, null);
    }

    /** 标的全集：instruments 全表（上游 _get_symbols 读 instruments.parquet 同源）。 */
    private List<String> universe() {
        List<String> symbols = new ArrayList<>(instruments.all().keySet());
        Collections.sort(symbols);
        return symbols;
    }

    /** 单表同步（包私有供测试）：returns 写入行数。 */
    int syncTable(String table, String apiKey, List<String> symbols) {
        if (symbols.isEmpty()) {
            return 0;
        }
        if ("shares".equals(table)) {
            log.info("扶摇无股本接口, shares 表跳过 (已有数据保留)");
            return 0;
        }
        if ("metrics".equals(table)) {
            return syncMetrics(symbols, apiKey);
        }
        if (STATEMENT_ENDPOINTS.containsKey(table)) {
            return syncStatementHistory(table, symbols, apiKey);
        }
        return 0;
    }

    /**
     * 报表历史累积同步（上游 _sync_history_table_for_symbols 直移）：存量标的只拉
     * 最新期、缺失标的补 8 期历史，按 (symbol, period_end) 合并写回。
     */
    int syncStatementHistory(String table, List<String> symbols, String apiKey) {
        List<Map<String, Object>> existing = store.readTable(table);
        if (!store.hasHistoryKeys(existing)) {
            return store.writeTable(table, fetchStatements(table, symbols, HISTORY_PERIODS, apiKey));
        }
        Set<String> existingSymbols = new HashSet<>();
        for (Map<String, Object> row : existing) {
            existingSymbols.add(String.valueOf(row.get("symbol")));
        }
        List<String> missing = new ArrayList<>();
        List<String> current = new ArrayList<>();
        for (String symbol : symbols) {
            (existingSymbols.contains(symbol) ? current : missing).add(symbol);
        }
        List<Map<String, Object>> missingHistory = missing.isEmpty()
                ? List.of() : fetchStatements(table, missing, HISTORY_PERIODS, apiKey);
        List<Map<String, Object>> latest = current.isEmpty()
                ? List.of() : fetchStatements(table, current, 1, apiKey);
        List<Map<String, Object>> merged =
                FinancialTableStore.mergeReportHistory(existing, missingHistory, latest);
        return store.writeTable(table, merged);
    }

    /** 单标的逐个拉取报表（上游 _financial_statements 直移）：节流 + 单标的失败跳过。 */
    List<Map<String, Object>> fetchStatements(String table, List<String> symbols,
                                              int limit, String apiKey) {
        Map<String, String> fieldMap = switch (table) {
            case "income" -> INCOME_FIELD_MAP;
            case "balance_sheet" -> BALANCE_FIELD_MAP;
            case "cash_flow" -> CASHFLOW_FIELD_MAP;
            default -> Map.of();
        };
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < symbols.size(); i++) {
            if (i > 0) {
                sleep();
            }
            String symbol = symbols.get(i);
            Optional<JsonNode> data;
            try {
                data = switch (table) {
                    case "income" -> fuyao.incomeStatements(apiKey, symbol, "quarterly", limit);
                    case "balance_sheet" -> fuyao.balanceSheets(apiKey, symbol, "quarterly", limit);
                    case "cash_flow" -> fuyao.cashFlowStatements(apiKey, symbol, "quarterly", limit);
                    default -> Optional.empty();
                };
            } catch (RuntimeException e) {
                log.warn("扶摇财务 {} {} 失败: {}", table, symbol, e.getMessage());
                continue;
            }
            if (data.isEmpty()) {
                continue;
            }
            for (JsonNode r : data.get().path("item")) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("symbol", symbol);
                row.put("period_end", isoOfMs(r.get("period_end_ms")));
                row.put("announce_date", isoOfMs(r.get("report_date_ms")));
                for (Map.Entry<String, String> e : fieldMap.entrySet()) {
                    row.put(e.getValue(), toFloat(r.get(e.getKey())));
                }
                // 扶摇独有数值字段以原名透传为扩展列（canonical 之外的增量信息）
                var names = r.fieldNames();
                while (names.hasNext()) {
                    String src = names.next();
                    JsonNode v = r.get(src);
                    if (!fieldMap.containsKey(src) && !row.containsKey(src)
                            && v != null && v.isNumber()) {
                        row.put(src, v.doubleValue());
                    }
                }
                out.add(row);
            }
        }
        return out;
    }

    /**
     * metrics 指标链（上游 _financial_metrics 直移）：恒单期——利润表 limit=1 反查
     * 最新披露期 → indicators 按 report 查 abilities → index_id 映射；
     * bps 由估值/行情快照推导。
     */
    int syncMetrics(List<String> symbols, String apiKey) {
        Map<String, JsonNode> latest = new LinkedHashMap<>();
        for (int i = 0; i < symbols.size(); i++) {
            if (i > 0) {
                sleep();
            }
            String symbol = symbols.get(i);
            try {
                var rows = fuyao.incomeStatements(apiKey, symbol, "quarterly", 1);
                if (rows.isPresent()) {
                    JsonNode first = rows.get().path("item").path(0);
                    if (!first.isMissingNode() && !first.isNull()) {
                        latest.put(symbol, first);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("扶摇财务 income {} 失败: {}", symbol, e.getMessage());
            }
        }
        if (latest.isEmpty()) {
            return 0;
        }
        Map<String, Double> bps = deriveBps(new ArrayList<>(new TreeMap<>(latest).keySet()), apiKey);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, JsonNode> e : latest.entrySet()) {
            String symbol = e.getKey();
            JsonNode r = e.getValue();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("symbol", symbol);
            row.put("period_end", isoOfMs(r.get("period_end_ms")));
            row.put("announce_date", isoOfMs(r.get("report_date_ms")));
            row.put("eps_basic", toFloat(r.get("basic_eps")));
            row.put("bps", bps.get(symbol));
            String report = reportOf(r);
            if (report != null) {
                try {
                    var abilities = fuyao.financialIndicators(apiKey, symbol, report);
                    if (abilities.isPresent()) {
                        for (JsonNode ability : abilities.get().path("abilities")) {
                            for (JsonNode ind : ability.path("indicators")) {
                                String indexId = ind.path("index_id").asText(null);
                                if (indexId == null || indexId.isBlank()) {
                                    continue;
                                }
                                Double value = toFloat(ind.get("value"));
                                if (value != null) {
                                    row.put(METRICS_FIELD_MAP.getOrDefault(indexId, indexId), value);
                                }
                            }
                        }
                    }
                } catch (RuntimeException ex) {
                    log.warn("扶摇指标 {} {} 失败: {}", symbol, report, ex.getMessage());
                }
            }
            rows.add(row);
        }
        List<Map<String, Object>> existing = store.readTable("metrics");
        List<Map<String, Object>> merged = store.hasHistoryKeys(existing)
                ? FinancialTableStore.mergeReportHistory(existing, rows) : rows;
        return store.writeTable("metrics", merged);
    }

    /** fiscal_year + fiscal_period(Q1..Q4/FY) → 指标接口 report 参数（yyyy-N）。 */
    private String reportOf(JsonNode r) {
        int quarter = reportQuarter(r.get("fiscal_period"));
        JsonNode year = r.get("fiscal_year");
        if (quarter <= 0 || year == null || !year.isNumber()) {
            return null;
        }
        return year.intValue() + "-" + quarter;
    }

    /** 上游 _report_quarter 直移：FY→4、Q1..Q4→1..4，其余/缺失 → 0（无报告期）。 */
    static int reportQuarter(JsonNode fiscalPeriod) {
        if (fiscalPeriod == null || fiscalPeriod.isNull()) {
            return 0;
        }
        String text = fiscalPeriod.asText("").trim().toUpperCase();
        if (text.isEmpty()) {
            return 0;
        }
        if ("FY".equals(text)) {
            return 4;
        }
        try {
            return Integer.parseInt(text.startsWith("Q") ? text.substring(1) : text);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * bps 推导（上游 _derive_bps 直移）：估值快照 pb_mrq 与行情快照最新价同源同刻 →
     * bps = price / pb_mrq。接口失败只影响 bps 列，不致命。
     */
    private Map<String, Double> deriveBps(List<String> symbols, String apiKey) {
        Map<String, Double> pb = new LinkedHashMap<>();
        Map<String, Double> price = new LinkedHashMap<>();
        for (int i = 0; i < symbols.size(); i += SNAPSHOT_BATCH) {
            if (i > 0) {
                sleep();
            }
            List<String> batch = symbols.subList(i, Math.min(i + SNAPSHOT_BATCH, symbols.size()));
            for (boolean valuation : new boolean[]{true, false}) {
                sleep();
                try {
                    Optional<JsonNode> data = valuation
                            ? fuyao.valuationsSnapshot(apiKey, batch)
                            : fuyao.snapshot(apiKey, batch);
                    if (data.isEmpty()) {
                        continue;
                    }
                    for (JsonNode row : data.get().path("item")) {
                        String code = row.path("thscode").asText(null);
                        Double value = toFloat(row.get(valuation ? "pb_mrq" : "last_price"));
                        if (code != null && value != null && value != 0) {
                            (valuation ? pb : price).put(code, value);
                        }
                    }
                } catch (RuntimeException e) {
                    log.warn("扶摇 bps 推导快照失败({} 只): {}", batch.size(), e.getMessage());
                }
            }
        }
        Map<String, Double> out = new LinkedHashMap<>();
        for (String symbol : symbols) {
            Double p = price.get(symbol);
            Double b = pb.get(symbol);
            if (p != null && b != null && b != 0) {
                out.put(symbol, p / b);
            }
        }
        return out;
    }

    private void sleep() {
        try {
            sleeper.sleep(Duration.ofMillis(INTERVAL_MS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("financial sync interrupted", e);
        }
    }

    /** 扶摇 *ms（上海零点）→ ISO 日期（上游 _iso_of_ms 同口径）；非法 → null 不伪造。 */
    static String isoOfMs(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        long ms;
        try {
            ms = node.asLong(Long.MIN_VALUE);
        } catch (NumberFormatException e) {
            return null;
        }
        if (ms == Long.MIN_VALUE) {
            return null;
        }
        return Instant.ofEpochMilli(ms + SH_MS)
                .atZone(ZoneOffset.UTC).toLocalDate().toString();
    }

    /** 上游 _to_float 直移：null/非数值/非有限 → null（不补零）。 */
    static Double toFloat(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            double v = node.doubleValue();
            return Double.isFinite(v) ? v : null;
        }
        if (!node.isTextual()) {
            return null;
        }
        try {
            double v = Double.parseDouble(node.asText().trim());
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
