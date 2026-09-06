package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.infrastructure.config.DataProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 数据面装配（票11）：Fuyao 客户端（双主源之一，ADR-0003）。
 * fuyao 动态限流 → 无本地限速档位；错误码退避固化在客户端内。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DataProperties.class)
public class FuyaoBeans {

    @Bean
    public FuyaoClient fuyaoClient(DataProperties properties) {
        WebClient client = WebClient.builder().baseUrl(properties.getFuyao().getBaseUrl()).build();
        return new FuyaoClient(client, Sleeper.threadSleep());
    }

    /** dump 预签名下载（票13）：即取即用 + 403 过期重签一次。 */
    @Bean
    public DumpDownloadService dumpDownloadService(FuyaoClient fuyaoClient) {
        return new DumpDownloadService(fuyaoClient);
    }
}
