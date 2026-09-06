/**
 * 领域层（domain）：纯 Java 领域逻辑——交易日历/市场口径、指标流水线、策略引擎、
 * 回测撮合、因子、监控规则、用户/配置聚合；{@code domain.gateway} 定义防腐层接口，
 * 实现位于 infrastructure。不依赖 Spring Web 与任何外部框架设施。
 */
package com.cosine.stock.domain;
