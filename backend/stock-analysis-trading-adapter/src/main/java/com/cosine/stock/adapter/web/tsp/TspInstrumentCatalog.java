package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 本地证券目录（票19，api-contract §2.3 instruments/search|names 的数据源）。
 *
 * <p>M1 无独立 instruments 表：以本地日K最新分区的 symbol 集为个股目录（TSP 数据面
 * 同源）。名称面（用户体系反馈 2026-09-13：搜索/名称兜底全是 symbol）——目录重建时
 * 经 {@link ParquetInstrumentsRepository#namesBySymbol} 接 instruments.parquet 真名，
 * 缺位回退 symbol；分区日期变更时惰性重建。
 *
 * <p><b>ETF/指数入册（checkpoint §三十六，上游 search 内存缓存含 etf 同语义）</b>：
 * instruments_etf / instruments_index 目录全量追加（asset_type 如实标注）——自选
 * 搜索「asset_types=stock,etf」可用，ETF 看板/分时闭环入口。个股条目仍以行情分区
 * 为域（有图可画）；ETF/指数条目来自各自目录表（未同步部署 → 目录空 → 搜索自然
 * 不出 ETF，诚实缺目录）。
 */
@Component
public class TspInstrumentCatalog {

    /** 单条目录：symbol 为 thscode；code 为裸代码；asset_type ∈ stock|etf|index。 */
    public record Entry(String symbol, String name, String code, String assetType) {
    }

    private final ParquetKlineRepository klineRepository;
    private final ParquetInstrumentsRepository instruments;
    private final ParquetInstrumentsRepository etfInstruments;
    private final ParquetInstrumentsRepository indexInstruments;
    private final Object lock = new Object();
    private volatile LocalDate cachedPartition;
    private volatile List<Entry> cached = List.of();

    public TspInstrumentCatalog(ParquetKlineRepository klineRepository,
                                ParquetInstrumentsRepository instruments,
                                @Qualifier("parquetEtfInstrumentsRepository")
                                ParquetInstrumentsRepository etfInstruments,
                                @Qualifier("parquetIndexInstrumentsRepository")
                                ParquetInstrumentsRepository indexInstruments) {
        this.klineRepository = klineRepository;
        this.instruments = instruments;
        this.etfInstruments = etfInstruments;
        this.indexInstruments = indexInstruments;
    }

    /** 全量目录（按 symbol 升序）；本地无数据时仅含 ETF/指数目录条目。 */
    public List<Entry> entries() {
        LocalDate latest = klineRepository.latestPartitionDate();
        List<Entry> etfEntries = entriesFrom(etfInstruments.all(), "etf");
        List<Entry> indexEntries = entriesFrom(indexInstruments.all(), "index");
        List<Entry> stockEntries = stockEntries(latest);
        List<Entry> all = new ArrayList<>(stockEntries.size() + etfEntries.size()
                + indexEntries.size());
        all.addAll(stockEntries);
        all.addAll(etfEntries);
        all.addAll(indexEntries);
        all.sort(Comparator.comparing(Entry::symbol));
        return List.copyOf(all);
    }

    /** 个股条目（行情分区域 + 名称 join）；无分区 → 空（cache 沿用票19 惰性重建）。 */
    private List<Entry> stockEntries(LocalDate latest) {
        if (latest == null) {
            return List.of();
        }
        List<Entry> snapshot = cached;
        if (!latest.equals(cachedPartition) || snapshot.isEmpty()) {
            synchronized (lock) {
                if (!latest.equals(cachedPartition) || cached.isEmpty()) {
                    List<KlineRowLite> rows = new ArrayList<>();
                    for (var row : klineRepository.readPartitionAll(latest)) {
                        rows.add(new KlineRowLite(row.symbol()));
                    }
                    Map<String, String> names = instruments.namesBySymbol(
                            rows.stream().map(KlineRowLite::symbol).toList());
                    List<Entry> entries = new ArrayList<>(rows.size());
                    for (KlineRowLite row : rows) {
                        String symbol = row.symbol();
                        int dot = symbol.indexOf('.');
                        String code = dot > 0 ? symbol.substring(0, dot) : symbol;
                        String realName = names.get(symbol);
                        entries.add(new Entry(symbol,
                                realName == null || realName.isBlank() ? symbol : realName,
                                code, "stock"));
                    }
                    entries.sort(Comparator.comparing(Entry::symbol));
                    cachedPartition = latest;
                    cached = List.copyOf(entries);
                }
            }
        }
        return cached;
    }

    /** ETF/指数条目：各自目录表全量（name 缺位回退 symbol；上游同布局）。 */
    private static List<Entry> entriesFrom(Map<String, ParquetInstrumentsRepository.InstrumentRow> rows,
                                           String assetType) {
        List<Entry> entries = new ArrayList<>(rows.size());
        for (var row : rows.values()) {
            String name = row.name() == null || row.name().isBlank() ? row.symbol() : row.name();
            entries.add(new Entry(row.symbol(), name, row.code(), assetType));
        }
        return entries;
    }

    /** 装载期轻量行（避免持有整行 K 线对象）。 */
    private record KlineRowLite(String symbol) {
    }
}
