package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.signal.SignalAiDefinition;

/**
 * 自定义信号（csg_）解析缝（checkpoint §二十一：信号库求值面物化）——
 * {@link StrategyBacktestService#loadSignals} 对 {@code csg_} 前缀 entry/exit id
 * 走本缝取声明式定义并逐日求值（builtin 走 registry、组合走
 * {@link StrategyBacktestRequest.CompositeLookup}，三源并行同一掩码管线）。
 *
 * <p>domain 不持有信号库存储面（纯 Java 边界不破，composite 缝同款）：
 * app 层注入「信号库读取 + {@code SignalAiDefinition} 校验」的实现。
 * 返回 null = 该 id 未登记（调用方 fail-closed 报错，registry.get 同语义）。
 */
@FunctionalInterface
public interface CustomSignalLookup {

    /** {@code csg_} 信号 id → 定义（kind ∈ entry/exit/both 决定列向）；null = 未知。 */
    CustomSignal lookup(String id);

    /** 信号库条目投影（id/kind 为信号库 JSON 侧形状；definition 已过白名单校验）。 */
    record CustomSignal(String id, String kind, SignalAiDefinition.Definition definition) {

        /** kind → 是否产生 entry 命中列（entry/both）。 */
        public boolean entryEnabled() {
            return !"exit".equals(kind);
        }

        /** kind → 是否产生 exit 命中列（exit/both）。 */
        public boolean exitEnabled() {
            return "exit".equals(kind) || "both".equals(kind);
        }
    }
}
