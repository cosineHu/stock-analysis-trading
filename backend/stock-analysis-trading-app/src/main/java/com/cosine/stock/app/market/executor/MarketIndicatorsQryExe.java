package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 市场指标查询（票 M2-05）：market_indicators Parquet 只读视图。
 * 市场指标为<b>全局数据</b>（ADR-0004：市场数据不随用户隔离）——温度计的
 * 「权重」才是用户级配置（config_definitions），值本身认证用户皆可读。
 */
@Component
public class MarketIndicatorsQryExe {

    private final ParquetMarketIndicatorsRepository repository;

    public MarketIndicatorsQryExe(ParquetMarketIndicatorsRepository repository) {
        this.repository = repository;
    }

    /** 最新快照（无任何落盘 → 空）。 */
    public Optional<ParquetMarketIndicatorsRepository.DatedIndicators> latest() {
        return repository.readLatest(null);
    }

    /** as-of 查询：≤ date 的最近快照（date 为分区日即精确取该日）。 */
    public Optional<ParquetMarketIndicatorsRepository.DatedIndicators> latestAsOf(LocalDate date) {
        return repository.readLatest(date);
    }

    /** [from,to] 闭区间快照（升序；端点 null = 该侧不设界）。 */
    public List<ParquetMarketIndicatorsRepository.DatedIndicators> range(LocalDate from,
                                                                         LocalDate to) {
        return repository.readRange(from, to);
    }
}
