package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 数据面装配（票10）：TickFlow 客户端（限速走 tiers.yaml 档位表）
 * + TSP 兼容 Parquet 日K存储。票12：实时配置属性 + 分钟K存储。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({DataProperties.class, RealtimeProperties.class})
public class TickFlowBeans {

    @Bean
    public RateLimitTierTable tickFlowTierTable() {
        return TickFlowTiers.loadDefault();
    }

    @Bean
    public TickFlowClient tickFlowClient(DataProperties properties,
                                         RateLimitTierTable tiers, Clock clock) {
        return new TickFlowClient(tickFlowWebClient(properties.getTickflow().getBaseUrl()),
                tiers, properties.getTickflow().getTier(), clock);
    }

    /**
     * WebClient 构造（生产与测试同源）。[M30 修] 批量日K响应可达 MB 级
     * （100 标的 × 万根 × ~100B）——WebClient 默认 256KB 缓冲上限会把大响应
     * 炸成 DataBufferLimitException，被 TickFlowClient.executeForData 的
     * WebClientResponseException 分支误报为「upstream error: status=200,
     * body=」（状态码 200 + 空体指纹，2026-11-20 指数回补 6 块全败实证）。
     * 提到 16MB 并保持全局（instruments/quotes/ex_factors 同客户端，小响应
     * 无影响）。
     */
    static WebClient tickFlowWebClient(String baseUrl) {
        return WebClient.builder()
                .baseUrl(baseUrl)
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
    }

    /** @Primary：既有消费方（dump 导入/enriched/K 线查询）均指个股面，无 qualifier 注入。 */
    @Bean
    @Primary
    public ParquetKlineRepository parquetKlineRepository(DataProperties properties) {
        return new ParquetKlineRepository(properties.getDir());
    }

    @Bean
    public ParquetKlineRepository parquetIndexKlineRepository(DataProperties properties) {
        return new ParquetKlineRepository(properties.getDir(), "kline_index_daily");
    }

    /** ETF 日K（模拟盘成交定价用原始价；spec .scratch/paper/ 票02）。 */
    @Bean
    public ParquetKlineRepository parquetEtfKlineRepository(DataProperties properties) {
        return new ParquetKlineRepository(properties.getDir(), "kline_etf_daily");
    }

    /** @Primary：既有消费方（dump 导入/enriched）均指个股目录面，无 qualifier 注入。 */
    @Bean
    @Primary
    public ParquetInstrumentsRepository parquetInstrumentsRepository(DataProperties properties) {
        return new ParquetInstrumentsRepository(properties.getDir());
    }

    /** 指数标的目录分表（checkpoint §三十三；上游 instruments_index 物理分存同构）。 */
    @Bean
    public ParquetInstrumentsRepository parquetIndexInstrumentsRepository(
            DataProperties properties) {
        return new ParquetInstrumentsRepository(properties.getDir(), "instruments_index");
    }

    /** ETF 标的目录分表（checkpoint §三十四；上游 instruments_etf 物理分存同构）。 */
    @Bean
    public ParquetInstrumentsRepository parquetEtfInstrumentsRepository(
            DataProperties properties) {
        return new ParquetInstrumentsRepository(properties.getDir(), "instruments_etf");
    }

    @Bean
    public ExtDataStore extDataStore(DataProperties properties) {
        return new ExtDataStore(properties.getDir());
    }

    /**
     * 分钟K存储（票12，{dir}/kline_minute/date= 分区）。
     * @Primary：既有消费方（MinuteKlineQryExe/GapRepair/Scan）均指个股面，无 qualifier 注入。
     */
    @Bean
    @Primary
    public ParquetMinuteKlineRepository parquetMinuteKlineRepository(DataProperties properties) {
        return new ParquetMinuteKlineRepository(properties.getDir());
    }

    /** ETF 分钟K分表（checkpoint §三十六；上游 kline_etf_minute/date= 同布局）。 */
    @Bean
    public ParquetMinuteKlineRepository parquetEtfMinuteKlineRepository(DataProperties properties) {
        return new ParquetMinuteKlineRepository(properties.getDir(), "kline_etf_minute");
    }

    /**
     * 复权因子存储（票14，TSP 兼容 {dir}/adj_factor/all.parquet）。
     * @Primary：既有消费方（AdjustmentSyncExe/EnrichedUpdateExe）均指个股面，无 qualifier 注入。
     */
    @Bean
    @Primary
    public ParquetAdjFactorRepository parquetAdjFactorRepository(DataProperties properties) {
        return new ParquetAdjFactorRepository(properties.getDir());
    }

    /** ETF 复权因子分表（checkpoint §三十五；上游 adj_factor_etf/all.parquet 同布局）。 */
    @Bean
    public ParquetAdjFactorRepository parquetEtfAdjFactorRepository(DataProperties properties) {
        return new ParquetAdjFactorRepository(properties.getDir(), "adj_factor_etf");
    }

    /**
     * enriched 日K存储（票 M2-04，TSP 兼容 {dir}/kline_daily_enriched/date=YYYY-MM-DD/part.parquet）。
     * @Primary：既有消费方（Screener/K 线查询/enriched 读写）均指个股面，无 qualifier 注入。
     */
    @Bean
    @Primary
    public ParquetEnrichedRepository parquetEnrichedRepository(DataProperties properties) {
        return new ParquetEnrichedRepository(properties.getDir());
    }

    /** ETF enriched 分表（checkpoint §三十五；上游 kline_etf_enriched/date= 分区同布局）。 */
    @Bean
    public ParquetEnrichedRepository parquetEtfEnrichedRepository(DataProperties properties) {
        return new ParquetEnrichedRepository(properties.getDir(), "kline_etf_enriched");
    }

    /** 市场级派生指标存储（票 M2-05，{dir}/market_indicators/date=YYYY-MM-DD/part.parquet 每日单行）。 */
    @Bean
    public ParquetMarketIndicatorsRepository parquetMarketIndicatorsRepository(DataProperties properties) {
        return new ParquetMarketIndicatorsRepository(properties.getDir());
    }
}
