package com.cosine.stock.app.data.executor;

import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.storage.financial.FinancialTableStore;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 数据面状态查询（票 M2-09 点亮补缺）：{@code GET /api/data/status} 执行器。
 * Screener 页的 as_of 唯一来源即本端点的 {@code enriched.latest_date}（缺它
 * 页面日期不初始化、自动运行链不触发）。
 *
 * <p><b>表位真值演进</b>：§四十 点亮 etf 三表位；§四十二 收口其余槽位——
 * {@code daily}（kline_daily footer 口径，TableStats 形；vendor Data 页
 * hasData 门只认 instruments/daily 两键，本槽位非 null 即解锁整页）、
 * {@code index_daily}（kline_index_daily 同构）、{@code index_instruments}
 * （rows/symbols_covered/named，latest_as_of 恒 null——本仓目录无 as_of 列）、
 * {@code adj_factor}（单文件 all.parquet；日期边界对齐 kline_daily 覆盖区间
 * ——上游 `_safe_aggregate_adj_factor` 同语义）、{@code minute}（分区目录
 * 轻量口径：rows/symbols_covered 恒 0，只报日期边界与交易日数——上游
 * `_safe_aggregate_minute` 同形）、{@code financials}（五表 rows/symbols，
 * 上游 `_safe_aggregate_financials` 同形）。{@code instruments}（个股目录）
 * 本仓无该数据面（个股标的目录从 kline 分区推导，无 instruments parquet
 * 写入方）——诚实保持 null（偏差文档记录）；{@code index_enriched} 同理
 * （指数无复权/停牌面，raw 即口径，无 enriched 分表）。统计全程 footer
 * 元数据/目录名口径（不读数据页；adj_factor/financials 例外——单文件/
 * 小表全读，上游同款），损坏分区跳过；enriched 缺席（冷启动）→ null +
 * storage 全零（优雅降级，不 500）。
 */
@Component
public class DataStatusQryExe {

    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetEnrichedRepository etfEnrichedRepository;
    private final ParquetKlineRepository etfKlineRepository;
    private final ParquetInstrumentsRepository etfInstrumentsRepository;
    private final ParquetKlineRepository klineRepository;
    private final ParquetKlineRepository indexKlineRepository;
    private final ParquetInstrumentsRepository indexInstrumentsRepository;
    private final ParquetAdjFactorRepository adjFactorRepository;
    private final ParquetMinuteKlineRepository minuteRepository;
    private final FinancialTableStore financialTableStore;

    public DataStatusQryExe(ParquetEnrichedRepository enrichedRepository,
                            @Qualifier("parquetEtfEnrichedRepository")
                            ParquetEnrichedRepository etfEnrichedRepository,
                            @Qualifier("parquetEtfKlineRepository")
                            ParquetKlineRepository etfKlineRepository,
                            @Qualifier("parquetEtfInstrumentsRepository")
                            ParquetInstrumentsRepository etfInstrumentsRepository,
                            ParquetKlineRepository klineRepository,
                            @Qualifier("parquetIndexKlineRepository")
                            ParquetKlineRepository indexKlineRepository,
                            @Qualifier("parquetIndexInstrumentsRepository")
                            ParquetInstrumentsRepository indexInstrumentsRepository,
                            ParquetAdjFactorRepository adjFactorRepository,
                            ParquetMinuteKlineRepository minuteRepository,
                            FinancialTableStore financialTableStore) {
        this.enrichedRepository = enrichedRepository;
        this.etfEnrichedRepository = etfEnrichedRepository;
        this.etfKlineRepository = etfKlineRepository;
        this.etfInstrumentsRepository = etfInstrumentsRepository;
        this.klineRepository = klineRepository;
        this.indexKlineRepository = indexKlineRepository;
        this.indexInstrumentsRepository = indexInstrumentsRepository;
        this.adjFactorRepository = adjFactorRepository;
        this.minuteRepository = minuteRepository;
        this.financialTableStore = financialTableStore;
    }

    /** GET /api/data/status：TSP DataStatus 形状（§四十二 起全槽位真值；
     * instruments/index_enriched 无数据面如实 null）。 */
    public Map<String, Object> status() {
        ParquetEnrichedRepository.EnrichedStorageStats stats = enrichedRepository.storageStats();
        List<LocalDate> dates = enrichedRepository.partitionDatesDesc();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("daily", dailyTable(klineRepository));
        body.put("enriched", dates.isEmpty() ? null : enrichedTable(dates, stats));
        body.put("index_daily", dailyTable(indexKlineRepository));
        body.put("index_enriched", null);
        body.put("index_instruments", instrumentsTable(indexInstrumentsRepository));
        // ETF 三表位真值（checkpoint §三十四/三十五/四十：数据链已通）
        body.put("etf_daily", etfDailyTable());
        body.put("etf_enriched", etfEnrichedTable());
        body.put("etf_instruments", instrumentsTable(etfInstrumentsRepository));
        body.put("minute", minuteTable());
        body.put("adj_factor", adjFactorTable());
        // 个股目录面：本仓无 instruments parquet 写入方（标的目录从 kline 分区
        // 推导）——诚实 null（m2 偏差 B1 记录）
        body.put("instruments", null);
        body.put("financials", financialsTable());
        body.put("storage", storage(dates, stats));
        return body;
    }

    /** enriched TableStats：latest/earliest（date= 分区即交易日）、行数（footer）、
     * symbols_covered（最新分区 footer 行数——写入侧分区 symbol 唯一不变量下
     * 等于标的数；损坏 → null 前端容错，不做全分区数据页解码）。 */
    private Map<String, Object> enrichedTable(List<LocalDate> dates,
                                              ParquetEnrichedRepository.EnrichedStorageStats stats) {
        LocalDate latest = dates.get(0);
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("rows", stats.rows());
        table.put("earliest_date", dates.get(dates.size() - 1).toString());
        table.put("latest_date", latest.toString());
        table.put("symbols_covered", enrichedRepository.latestPartitionRowCount());
        table.put("trading_days", dates.size());
        return table;
    }

    /** 日K TableStats（个股/指数同构复用；§四十二）：footer 行数 + 分区日期
     * 边界 + 最新分区行数作 symbols_covered（分区 symbol 唯一不变量）。
     * 无数据 → null。 */
    private Map<String, Object> dailyTable(ParquetKlineRepository repo) {
        List<LocalDate> dates = repo.partitionDatesDesc();
        if (dates.isEmpty()) {
            return null;
        }
        ParquetKlineRepository.KlineStorageStats stats = repo.storageStats();
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("rows", stats.rows());
        table.put("earliest_date", dates.get(dates.size() - 1).toString());
        table.put("latest_date", dates.get(0).toString());
        table.put("symbols_covered", repo.latestPartitionRowCount());
        table.put("trading_days", dates.size());
        return table;
    }

    /** etf_daily 表位（上游 `_safe_aggregate_etf_daily` 归一化输出形状：rows/
     * earliest_date/latest_date/symbols_covered/trading_days——§四十一 勘误：
     * SQL 内别名 earliest/latest 是中间列名，上游返回 dict 已归一化为
     * *_date/symbols_covered，vendor Data 页按 TableStats 读键）。footer 口径 +
     * 最新分区行数作 symbols_covered——分区 symbol 唯一不变量同个股面。
     * 无数据 → null（优雅降级）。 */
    private Map<String, Object> etfDailyTable() {
        return dailyTable(etfKlineRepository);
    }

    /** etf_enriched 表位（与个股 enrichedTable 同形——日期键 earliest_date/
     * latest_date 既有本仓契约）。无数据 → null。 */
    private Map<String, Object> etfEnrichedTable() {
        List<LocalDate> dates = etfEnrichedRepository.partitionDatesDesc();
        if (dates.isEmpty()) {
            return null;
        }
        return enrichedTable(dates, etfEnrichedRepository.storageStats());
    }

    /** 目录表位（指数/ETF 同构复用；§四十二）：rows/symbols_covered/named 三键
     * （上游 InstrumentsStats 形）；latest_as_of 恒 null——本仓 InstrumentRow
     * 无 as_of 列（上游指数目录同返 None）。无数据 → null。 */
    private Map<String, Object> instrumentsTable(ParquetInstrumentsRepository repo) {
        var all = repo.all();
        if (all.isEmpty()) {
            return null;
        }
        long named = all.values().stream()
                .filter(r -> r.name() != null && !r.name().isBlank())
                .count();
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("rows", (long) all.size());
        table.put("symbols_covered", (long) all.size());
        table.put("latest_as_of", null);
        table.put("named", named);
        return table;
    }

    /** 分钟K表位（§四十二）：分区目录轻量口径——rows/symbols_covered 恒 0
     * （上游 `_safe_aggregate_minute` 不做全表扫描同形），只报日期边界与
     * 交易日数。无分区 → null。 */
    private Map<String, Object> minuteTable() {
        List<LocalDate> dates = minuteRepository.partitionDatesDesc();
        if (dates.isEmpty()) {
            return null;
        }
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("rows", 0L);
        table.put("earliest_date", dates.get(dates.size() - 1).toString());
        table.put("latest_date", dates.get(0).toString());
        table.put("symbols_covered", 0L);
        table.put("trading_days", dates.size());
        return table;
    }

    /** 复权因子表位（§四十二）：单文件 all.parquet 全读（事件表量小，上游
     * 同款直查）；日期边界对齐 kline_daily 覆盖区间（上游 `_safe_aggregate_
     * adj_factor` 语义——adj_factor 本身只有事件日，边界取日K面才是页面要的
     * 覆盖区间）；无日K → null。 */
    private Map<String, Object> adjFactorTable() {
        List<LocalDate> dailyDates = klineRepository.partitionDatesDesc();
        if (dailyDates.isEmpty()) {
            return null;
        }
        LocalDate min = dailyDates.get(dailyDates.size() - 1);
        LocalDate max = dailyDates.get(0);
        List<AdjustmentFactor> factors = adjFactorRepository.readAll();
        Set<String> symbols = new HashSet<>();
        Set<LocalDate> tradeDates = new HashSet<>();
        for (AdjustmentFactor f : factors) {
            if (!f.tradeDate().isBefore(min) && !f.tradeDate().isAfter(max)) {
                symbols.add(f.symbol());
                tradeDates.add(f.tradeDate());
            }
        }
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("rows", (long) factors.size());
        table.put("symbols_covered", (long) symbols.size());
        table.put("earliest_date", min.toString());
        table.put("latest_date", max.toString());
        table.put("trading_days", tradeDates.size());
        return table;
    }

    /** 财务表位（§四十二）：五表 rows/symbols + 总行数（上游 `_safe_aggregate_
     * financials` 同形）；全空 → null。 */
    private Map<String, Object> financialsTable() {
        Map<String, Object> tables = new LinkedHashMap<>();
        long totalRows = 0;
        for (String table : FinancialTableStore.TABLES) {
            List<Map<String, Object>> rows = financialTableStore.readTable(table);
            Set<Object> symbols = new HashSet<>();
            for (Map<String, Object> row : rows) {
                Object symbol = row.get("symbol");
                if (symbol != null) {
                    symbols.add(symbol);
                }
            }
            Map<String, Object> per = new LinkedHashMap<>();
            per.put("rows", rows.isEmpty() ? 0L : (long) rows.size());
            per.put("symbols", (long) symbols.size());
            tables.put(table, per);
            totalRows += rows.size();
        }
        if (totalRows == 0) {
            return null;
        }
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("rows", totalRows);
        table.put("tables", tables);
        return table;
    }

    /** storage 块：enriched + daily/minute/adj_factor 真实聚合（§四十二），
     * instruments 0（无目录面）；total_size_mb = 各面合计（前端非可选键）。 */
    private Map<String, Object> storage(List<LocalDate> dates,
                                        ParquetEnrichedRepository.EnrichedStorageStats stats) {
        ParquetKlineRepository.KlineStorageStats daily = klineRepository.storageStats();
        ParquetMinuteKlineRepository.MinuteStorageStats minute = minuteRepository.storageStats();
        long adjBytes = adjFactorRepository.fileBytes();
        double enrichedMb = mb(stats.bytes());
        double dailyMb = mb(daily.bytes());
        double minuteMb = mb(minute.bytes());
        double adjMb = mb(adjBytes);
        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("daily_files", daily.files());
        storage.put("daily_size_mb", dailyMb);
        storage.put("enriched_files", stats.files());
        storage.put("enriched_size_mb", enrichedMb);
        storage.put("minute_files", minute.files());
        storage.put("minute_size_mb", minuteMb);
        storage.put("adj_factor_files", adjBytes > 0 ? 1 : 0);
        storage.put("adj_factor_size_mb", adjMb);
        storage.put("instruments_files", 0);
        storage.put("instruments_size_mb", 0);
        storage.put("total_size_mb",
                Math.round((enrichedMb + dailyMb + minuteMb + adjMb) * 100) / 100.0);
        return storage;
    }

    private static double mb(long bytes) {
        return Math.round(bytes / 1024.0 / 1024.0 * 100) / 100.0;
    }
}
