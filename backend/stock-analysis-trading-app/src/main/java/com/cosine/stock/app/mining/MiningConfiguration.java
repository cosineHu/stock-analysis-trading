package com.cosine.stock.app.mining;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * mining 装配面（票 M4.5-03）：启用 {@link MiningSidecarProperties}
 * （app.data 面由 infrastructure FuyaoBeans/TickFlowBeans 的
 * {@code @EnableConfigurationProperties} 惯例注册，app 层自注册同式）。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MiningSidecarProperties.class)
class MiningConfiguration {
}
