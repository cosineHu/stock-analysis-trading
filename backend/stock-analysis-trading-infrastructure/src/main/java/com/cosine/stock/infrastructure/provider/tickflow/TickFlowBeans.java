package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Clock;

/**
 * 数据面装配（票10）：TickFlow 客户端（限速走 tiers.yaml 档位表）
 * + TSP 兼容 Parquet 日K存储。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DataProperties.class)
public class TickFlowBeans {

    @Bean
    public RateLimitTierTable tickFlowTierTable() {
        return TickFlowTiers.loadDefault();
    }

    @Bean
    public TickFlowClient tickFlowClient(DataProperties properties,
                                         RateLimitTierTable tiers, Clock clock) {
        WebClient client = WebClient.builder().baseUrl(properties.getTickflow().getBaseUrl()).build();
        return new TickFlowClient(client, tiers, properties.getTickflow().getTier(), clock);
    }

    @Bean
    public ParquetKlineRepository parquetKlineRepository(DataProperties properties) {
        return new ParquetKlineRepository(properties.getDir());
    }
}
