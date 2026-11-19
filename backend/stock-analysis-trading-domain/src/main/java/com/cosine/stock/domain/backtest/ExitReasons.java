package com.cosine.stock.domain.backtest;

/**
 * 退出理由常量收口（M16-P1）：七值此前只在 {@link TradeRecord} javadoc 约定、
 * 字符串字面量散落引擎多处——收口为常量，语义零变更。
 *
 * <p>退出优先级（高→低）：pending_exit（历史挂单沿用最初触发理由）&gt;
 * 风控（{@link #STOP_LOSS} / {@link #TRAILING_STOP} / {@link #TRAILING_TAKE_PROFIT}
 * 并列取先）&gt; {@link #SIGNAL}（卖点）&gt; {@link #MAX_HOLD}（到期）&gt;
 * {@link #END}（末日/强平）。
 */
public final class ExitReasons {

    public static final String SIGNAL = "signal";
    public static final String STOP_LOSS = "stop_loss";
    public static final String TAKE_PROFIT = "take_profit";
    public static final String TRAILING_STOP = "trailing_stop";
    public static final String TRAILING_TAKE_PROFIT = "trailing_take_profit";
    public static final String MAX_HOLD = "max_hold";
    public static final String END = "end";

    private ExitReasons() {
    }
}
