package com.cosine.stock.domain.strategy;

/**
 * 策略单标的单日信号（票 M2-06）。
 *
 * <p>对齐 TSP SignalMatrix 的 entry/exit 两通道（matrix_native 策略逐格布尔）：
 * {@code hit} = 入场/命中（screener 消费），{@code exit} = 出场信号（回测执行通道）。
 * score 为评分接口预留（TSP META.scoring 截面评分随后续票接线；factor_rank_research
 * 直接产出截面分）。
 *
 * @param hit   入场/命中布尔
 * @param exit  出场信号布尔
 * @param score 评分（可 null = 未评分）
 * @param note  备注（可 null）
 */
public record StrategySignal(boolean hit, boolean exit, Double score, String note) {

    public static StrategySignal of(boolean hit, boolean exit) {
        return new StrategySignal(hit, exit, null, null);
    }

    public static StrategySignal entry(boolean hit) {
        return of(hit, false);
    }

    public static StrategySignal none() {
        return of(false, false);
    }

    public static StrategySignal scored(boolean hit, boolean exit, double score) {
        return new StrategySignal(hit, exit, score, null);
    }
}
