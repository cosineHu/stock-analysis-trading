package com.cosine.stock.app.kline.executor;

import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 资产类型解析（checkpoint §三十六；上游 KlineRepository.resolve_asset_type
 * 对偶——<b>目录法</b>：symbol ∈ instruments_etf 集合 → etf，∈ instruments_index
 * 集合 → index，否则 stock。非前缀猜测：ETF/指数代码段与个股重叠（600xxx 等
 * 沪 ETF 与个股同段），目录缺档（未同步部署）→ 退回 stock 是<b>诚实缺目录</b>
 * 语义——查询落空面，不误路由（上游 memo 集合同为目录驱动）。
 *
 * <p>消费方：日K查询三路路由（{@link KlineDailyQryExe}）、分钟读写分表
 * （MinuteKlineQryExe / MinuteGapRepairExe）、搜索目录 asset_types 过滤
 * （TspInstrumentCatalog）。
 */
@Component
public class AssetTypeResolver {

    public static final String STOCK = "stock";
    public static final String ETF = "etf";
    public static final String INDEX = "index";

    private final ParquetInstrumentsRepository etfInstruments;
    private final ParquetInstrumentsRepository indexInstruments;

    /** 目录集合 memo（上游 get_etf_symbol_set/get_index_symbol_set 同语义）：
     * 目录由管道日更，60s TTL 秒级陈旧无诚实性问题；批量调用免 N×2 次 parquet 读。 */
    private static final long MEMO_TTL_MS = 60_000;
    private volatile java.util.Set<String> etfSetMemo = java.util.Set.of();
    private volatile java.util.Set<String> indexSetMemo = java.util.Set.of();
    private volatile long memoAt;

    public AssetTypeResolver(
            @Qualifier("parquetEtfInstrumentsRepository")
            ParquetInstrumentsRepository etfInstruments,
            @Qualifier("parquetIndexInstrumentsRepository")
            ParquetInstrumentsRepository indexInstruments) {
        this.etfInstruments = etfInstruments;
        this.indexInstruments = indexInstruments;
    }

    /** 按目录集合判定（上游 resolve_asset_type 同序：etf → index → stock 缺省）。 */
    public String resolve(String thscode) {
        refreshMemoIfStale();
        if (etfSetMemo.contains(thscode)) {
            return ETF;
        }
        if (indexSetMemo.contains(thscode)) {
            return INDEX;
        }
        return STOCK;
    }

    private void refreshMemoIfStale() {
        long now = System.currentTimeMillis();
        if (now - memoAt < MEMO_TTL_MS) {
            return;
        }
        synchronized (this) {
            if (now - memoAt < MEMO_TTL_MS) {
                return;
            }
            etfSetMemo = java.util.Set.copyOf(etfInstruments.all().keySet());
            indexSetMemo = java.util.Set.copyOf(indexInstruments.all().keySet());
            memoAt = now;
        }
    }
}
