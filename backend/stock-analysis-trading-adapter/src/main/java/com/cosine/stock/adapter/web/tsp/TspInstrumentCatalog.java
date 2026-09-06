package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 本地证券目录（票19，api-contract §2.3 instruments/search|names 的数据源）。
 *
 * <p>M1 无独立 instruments 表：以本地日K最新分区的 symbol 集为目录（TSP 数据面
 * 同源）。name 暂以 symbol 兜底（名称列来自 instruments.parquet，属 M2 数据面，
 * 偏差表记录）；分区日期变更时惰性重建。
 */
@Component
public class TspInstrumentCatalog {

    /** 单条目录：symbol 为 thscode；code 为裸代码；asset_type M1 恒 stock（无法本地区分）。 */
    public record Entry(String symbol, String name, String code, String assetType) {
    }

    private final ParquetKlineRepository klineRepository;
    private final Object lock = new Object();
    private volatile LocalDate cachedPartition;
    private volatile List<Entry> cached = List.of();

    public TspInstrumentCatalog(ParquetKlineRepository klineRepository) {
        this.klineRepository = klineRepository;
    }

    /** 全量目录（按 symbol 升序）；本地无数据时为空。 */
    public List<Entry> entries() {
        LocalDate latest = klineRepository.latestPartitionDate();
        if (latest == null) {
            return List.of();
        }
        List<Entry> snapshot = cached;
        if (!latest.equals(cachedPartition) || snapshot.isEmpty()) {
            synchronized (lock) {
                if (!latest.equals(cachedPartition) || cached.isEmpty()) {
                    List<Entry> entries = new ArrayList<>();
                    for (var row : klineRepository.readPartitionAll(latest)) {
                        String symbol = row.symbol();
                        int dot = symbol.indexOf('.');
                        String code = dot > 0 ? symbol.substring(0, dot) : symbol;
                        entries.add(new Entry(symbol, symbol, code, "stock"));
                    }
                    entries.sort(Comparator.comparing(Entry::symbol));
                    cachedPartition = latest;
                    cached = List.copyOf(entries);
                }
            }
        }
        return cached;
    }
}
