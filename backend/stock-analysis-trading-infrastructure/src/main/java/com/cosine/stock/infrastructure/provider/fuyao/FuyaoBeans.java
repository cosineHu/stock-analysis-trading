package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.infrastructure.config.DataProperties;

import java.time.Duration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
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
        // 响应超时 10s：JSON API 调用（含交互式 limit-ladder 请求线程）不被上游
        // 挂死；dump 预签名大文件下载走 DumpDownloadService 独立 HttpClient，不受此限
        reactor.netty.http.client.HttpClient netty = reactor.netty.http.client.HttpClient.create()
                .responseTimeout(Duration.ofSeconds(10));
        WebClient client = WebClient.builder()
                .baseUrl(properties.getFuyao().getBaseUrl())
                .clientConnector(new ReactorClientHttpConnector(netty))
                .build();
        return new FuyaoClient(client, Sleeper.threadSleep());
    }

    /** dump 预签名下载（票13）：即取即用 + 403 过期重签一次。 */
    @Bean
    public DumpDownloadService dumpDownloadService(FuyaoClient fuyaoClient) {
        return new DumpDownloadService(fuyaoClient);
    }
}
