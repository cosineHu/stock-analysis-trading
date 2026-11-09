package com.cosine.stock.app.backtest;

import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 日K数据世代戳来源（TSP _daily_data_revisions 对偶，B 组 #14 回移）。
 *
 * <p>上游以 daily_integrity_state.json 的 per-asset 修订计数为世代（本仓无该
 * 子系统——登记偏差）；本仓以 enriched 分区面世代为戳：最新分区日 + 分区数。
 * 分区落盘（盘后管道 enriched 步骤）即世代前进，回测任务创建时取戳、完成时
 * 对账——执行期间数据被修正的结果作废。三资产键共用同一分区面世代
 * （Java enriched 存储不按资产类型分面，粗粒度同戳宁可多失效不漏失效）。
 */
@Component
public class EnrichedDataRevisionSource implements BacktestJobRegistry.RevisionSource {

    private final ParquetEnrichedRepository enrichedRepository;

    public EnrichedDataRevisionSource(ParquetEnrichedRepository enrichedRepository) {
        this.enrichedRepository = enrichedRepository;
    }

    @Override
    public Map<String, String> revisions() {
        List<LocalDate> partitions = enrichedRepository.partitionDatesDesc();
        String stamp = (partitions.isEmpty() ? "empty"
                : partitions.get(0).toString()) + "#" + partitions.size();
        return Map.of("stock", stamp, "etf", stamp, "index", stamp);
    }
}
