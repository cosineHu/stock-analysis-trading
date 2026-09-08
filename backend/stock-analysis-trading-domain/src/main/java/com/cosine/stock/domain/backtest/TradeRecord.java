package com.cosine.stock.domain.backtest;

import java.time.LocalDate;

/**
 * 逐笔交易记录（移植 TSP {@code TradeRecord} dataclass，字段一一对应）。
 *
 * <p>价格/金额/比例字段为引擎已四舍五入（Python round 半开银行家）的终值；
 * {@code exitReason} ∈ signal / stop_loss / take_profit / trailing_stop /
 * trailing_take_profit / max_hold / end。退出优先级（高→低）：
 * pending_exit（历史挂单）&gt; 风控（止损/移动止损/移动止盈）&gt; signal（卖点）
 * &gt; max_hold（到期）&gt; end。
 *
 * @param exitSignalId    仅当该腿由信号触发时填充（受阻挂单沿用最初触发的信号 id）；
 *                        止损/止盈/到期等非信号退出为 null
 * @param blockedExitDays 卖出受阻（一字跌停/停牌）累计天数
 */
public record TradeRecord(
        String symbol,
        String name,
        LocalDate entryDate,
        LocalDate exitDate,
        double entryPrice,
        double exitPrice,
        double pnlPct,
        int duration,
        String exitReason,
        double shares,
        double lots,
        double positionPct,
        double entryValue,
        double exitValue,
        double pnlAmount,
        double entryScore,
        LocalDate entrySignalDate,
        LocalDate exitSignalDate,
        int blockedExitDays,
        String entrySignalId,
        String exitSignalId) {
}
