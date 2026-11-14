package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.infrastructure.config.DataProperties;

import java.time.Duration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * 基金域装配（§10.11 基金 MVP）：{@link FuyaoFundClient} 独立 bean（不并入
 * {@link FuyaoBeans}——工单明示基金面独立新类，避免与 FuyaoClient 并行改动面
 * 冲突；base-url 复用同一 app.fuyao.base-url 配置）。响应超时/无本地限速口径
 * 与 FuyaoClient bean 一致。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DataProperties.class)
public class FuyaoFundBeans {

    @Bean
    public FuyaoFundClient fuyaoFundClient(DataProperties properties) {
        reactor.netty.http.client.HttpClient netty = reactor.netty.http.client.HttpClient.create()
                .responseTimeout(Duration.ofSeconds(10));
        WebClient client = WebClient.builder()
                .baseUrl(properties.getFuyao().getBaseUrl())
                .clientConnector(new ReactorClientHttpConnector(netty))
                .build();
        return new FuyaoFundClient(client, Sleeper.threadSleep());
    }
}
