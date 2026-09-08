package com.cosine.stock.app.factor;

import com.cosine.stock.domain.factor.FactorRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 因子平台装配（票 M4-05）：因子注册表单例（目录/trial/后续票06 自定义因子
 * 共用同一实例，与 {@code ScreenerBeansConfig} 的策略注册表同模式）。
 */
@Configuration(proxyBeanMethods = false)
public class FactorBeansConfig {

    @Bean
    public FactorRegistry factorRegistry() {
        return FactorRegistry.withBuiltinDefaults();
    }
}
