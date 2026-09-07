package com.cosine.stock.app.screener;

import com.cosine.stock.domain.strategy.StrategyRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * screener 装配（票 M2-07）：策略注册表单例（编排/批量/目录共用同一实例，
 * 与票06 golden 测试的 {@code StrategyRegistry.withBuiltinDefaults()} 同源）。
 */
@Configuration(proxyBeanMethods = false)
public class ScreenerBeansConfig {

    @Bean
    public StrategyRegistry strategyRegistry() {
        return StrategyRegistry.withBuiltinDefaults();
    }
}
