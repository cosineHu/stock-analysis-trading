package com.cosine.stock.app.data.executor;

import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据面状态查询（票 M2-09 点亮补缺）：{@code GET /api/data/status} 执行器。
 * Screener 页的 as_of 唯一来源即本端点的 {@code enriched.latest_date}（缺它
 * 页面日期不初始化、自动运行链不触发）。
 *
 * <p>M2 数据面只有 enriched 日K 一张真实表（票 M2-04），按 TSP 契约形状如实
 * 透出其统计；其余表位（daily / index_daily / etf_daily / minute / adj_factor /
 * instruments / financials）M2 无数据面，恒 null（契约允许，偏差文档 B1 记录）；
 * storage 中仅 enriched 分区数/字节数为真实聚合，其余置 0。enriched 缺席
 * （冷启动）→ enriched=null + storage 全零（优雅降级，不 500）。统计全程
 * footer 元数据口径（O(分区数) 次 footer IO，不读数据页），损坏分区跳过。
 */
@Component
public class DataStatusQryExe {

    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetEnrichedRepository etfEnrichedRepository;
    private final ParquetKlineRepository etfKlineRepository;
    private final ParquetInstrumentsRepository etfInstrumentsRepository;

    public DataStatusQryExe(ParquetEnrichedRepository enrichedRepository,
                            @org.springframework.beans.factory.annotation.Qualifier("parquetEtfEnrichedRepository")
                            ParquetEnrichedRepository etfEnrichedRepository,
                            @org.springframework.beans.factory.annotation.Qualifier("parquetEtfKlineRepository")
                            ParquetKlineRepository etfKlineRepository,
                            @org.springframework.beans.factory.annotation.Qualifier("parquetEtfInstrumentsRepository")
                            ParquetInstrumentsRepository etfInstrumentsRepository) {
        this.enrichedRepository = enrichedRepository;
        this.etfEnrichedRepository = etfEnrichedRepository;
        this.etfKlineRepository = etfKlineRepository;
        this.etfInstrumentsRepository = etfInstrumentsRepository;
    }

    /** GET /api/data/status：TSP DataStatus 形状（enriched + etf 三表位真实统计，
     * checkpoint §四十；其余表位 null/0——daily/index/minute 面未接线如实缺位）。 */
    public Map<String, Object> status() {
        ParquetEnrichedRepository.EnrichedStorageStats stats = enrichedRepository.storageStats();
        List<LocalDate> dates = enrichedRepository.partitionDatesDesc();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("daily", null);
        body.put("enriched", dates.isEmpty() ? null : enrichedTable(dates, stats));
        body.put("index_daily", null);
        body.put("index_enriched", null);
        body.put("index_instruments", null);
        // ETF 三表位真值（checkpoint §三十四/三十五：kline_etf_daily + etf enriched
        // + instruments_etf 数据链已通——Data 页 etf 卡片点亮，vendor 前端消费上游
        // TableStats 同形）
        body.put("etf_daily", etfDailyTable());
        body.put("etf_enriched", etfEnrichedTable());
        body.put("etf_instruments", etfInstrumentsTable());
        body.put("minute", null);
        body.put("adj_factor", null);
        body.put("instruments", null);
        body.put("financials", null);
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

    /** etf_daily 表位（上游 _safe_aggregate_etf_daily 归一化输出形状：rows/
     * earliest_date/latest_date/symbols_covered/trading_days——§四十一 勘误：
     * SQL 内别名 earliest/latest 是中间列名，上游返回 dict 已归一化为
     * *_date/symbols_covered，vendor Data 页按 TableStats 读键）。footer 口径 +
     * 最新分区行数作 symbols_covered——分区 symbol 唯一不变量同个股面。
     * 无数据 → null（优雅降级）。 */
    private Map<String, Object> etfDailyTable() {
        List<LocalDate> dates = etfKlineRepository.partitionDatesDesc();
        if (dates.isEmpty()) {
            return null;
        }
        ParquetKlineRepository.KlineStorageStats stats = etfKlineRepository.storageStats();
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("rows", stats.rows());
        table.put("earliest_date", dates.get(dates.size() - 1).toString());
        table.put("latest_date", dates.get(0).toString());
        table.put("symbols_covered", etfKlineRepository.latestPartitionRowCount());
        table.put("trading_days", dates.size());
        return table;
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

    /** etf_instruments 表位（上游 _safe_aggregate_etf_instruments 形状：
     * rows/symbols/named 三键——单文件无分区面，无日期边界）。 */
    private Map<String, Object> etfInstrumentsTable() {
        var all = etfInstrumentsRepository.all();
        if (all.isEmpty()) {
            return null;
        }
        long named = all.values().stream()
                .filter(r -> r.name() != null && !r.name().isBlank())
                .count();
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("rows", (long) all.size());
        table.put("symbols", (long) all.size());
        table.put("named", named);
        return table;
    }

    /** storage 块：enriched 真实聚合（分区数、MB 两位小数），其余表位 0；
     * total_size_mb M2 仅 enriched 一张表 = enriched_size_mb（前端非可选键）。 */
    private static Map<String, Object> storage(List<LocalDate> dates,
                                               ParquetEnrichedRepository.EnrichedStorageStats stats) {
        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("daily_files", 0);
        storage.put("daily_size_mb", 0);
        storage.put("enriched_files", stats.files());
        storage.put("enriched_size_mb", Math.round(stats.bytes() / 1024.0 / 1024.0 * 100) / 100.0);
        storage.put("minute_files", 0);
        storage.put("minute_size_mb", 0);
        storage.put("adj_factor_files", 0);
        storage.put("adj_factor_size_mb", 0);
        storage.put("instruments_files", 0);
        storage.put("instruments_size_mb", 0);
        storage.put("total_size_mb", Math.round(stats.bytes() / 1024.0 / 1024.0 * 100) / 100.0);
        return storage;
    }
}
