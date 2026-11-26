package com.cosine.stock.app.realtime;

/**
 * 实时面状态端口（M148）：行级行情新鲜度判定只需要三件事——实时面是否开启、
 * 轮询间隔、今天是否交易日（null = 未知）。
 *
 * <p>独立成端口而不是直接依赖 {@code IntradayQuotePoller}：新鲜度是**读侧自述**，
 * 不该把轮询器的整条依赖链（fetcher/push/调度器）拖进查询执行器；单测用函数式
 * 替身即可覆盖判定矩阵。
 */
public interface QuoteSurfaceState {

    /** 实时面是否开启（本仓 = 轮询器在跑）。 */
    boolean enabled();

    /** 轮询间隔（秒，用于 max_age = max(90s, 3×interval)）。 */
    long intervalSec();

    /** 交易日判定：TRUE/FALSE = 探针结论；null = 未知（判定侧退化为周一至周五）。 */
    Boolean trading();
}
