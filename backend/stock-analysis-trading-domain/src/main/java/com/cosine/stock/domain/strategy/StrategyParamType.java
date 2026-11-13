package com.cosine.stock.domain.strategy;

/**
 * 策略参数类型（票 M2-06）。对齐 TSP builtin META["params"] 的 type 字段
 * （bool/int/float）；MAP 为本侧扩展（factor_rank_research 的 scoring/directions
 * 映射参数在 TSP 走 params 直传，META 未声明——本侧以 schema 显式声明、fail-closed）；
 * STRING 对齐 TSP type=select（composite 的 merge_mode，取值合法性由使用方 fail-closed）。
 */
public enum StrategyParamType {
    BOOL,
    INT,
    FLOAT,
    MAP,
    STRING,
}
