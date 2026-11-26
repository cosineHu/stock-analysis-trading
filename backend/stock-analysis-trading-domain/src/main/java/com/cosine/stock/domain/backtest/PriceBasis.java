package com.cosine.stock.domain.backtest;

/**
 * 回测价格口径（M150，上游 {@code BacktestPriceBasis = Literal["qfq","hfq","dynamic"]}）。
 *
 * <ul>
 *   <li>{@link #QFQ} 前复权（默认）：面板价格即前复权序列，整手/记账直接在面板价上算
 *       ——本仓既有口径；</li>
 *   <li>{@link #HFQ} 后复权：面板价格 = 前复权 × 标的 {@code total} 因子（PIT 无关的
 *       常数缩放，历史价抬到最新基准），同时逐 bar 携带 {@code scale = cum_t}（累计
 *       因子）——整手取整与成交金额必须回到<b>交易所口径</b>（价格 ÷ scale）再算，否则
 *       一手=100 股的约束被缩放破坏；</li>
 *   <li>{@code dynamic}：需要交易所报价回放（上游 {@code dynamic_daily}），本仓未移植，
 *       请求层显式拒绝。</li>
 * </ul>
 *
 * <p>两口径的收益率在无分红/送转窗口内数值等价；差异出现在<b>绝对价位</b>相关面：
 * 100 股整手取整、按价位设的过滤条件、成交金额的分位取整。
 */
public enum PriceBasis {

    QFQ,
    HFQ;

    /** 请求串 → 枚举；未知值返回 null（由调用方决定 400 文案）。 */
    public static PriceBasis parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return QFQ;
        }
        return switch (raw.trim()) {
            case "qfq" -> QFQ;
            case "hfq" -> HFQ;
            default -> null;
        };
    }

    public String wire() {
        return this == HFQ ? "hfq" : "qfq";
    }
}
