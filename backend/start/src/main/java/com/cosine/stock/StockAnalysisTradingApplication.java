package com.cosine.stock;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 启动入口：扫描本工程全部 COLA 分层模块（共享 base package com.cosine.stock）
 * 以及 COLA 组件（com.alibaba.cola：catchlog/extension/domain-starter 自动装配）。
 */
@SpringBootApplication(scanBasePackages = {"com.cosine.stock", "com.alibaba.cola"})
public class StockAnalysisTradingApplication {

    public static void main(String[] args) {
        SpringApplication.run(StockAnalysisTradingApplication.class, args);
    }

}
