package com.cosine.stock.domain.market;

import java.time.LocalDate;

/**
 * A 股涨跌停价规则（移植自 TSP price_limits.py，整数分半进位口径）。
 *
 * <p>板块规则：主板 10%；创业板/科创板 20%；北交所 30%。
 * 历史口径：2026-07-06 前主板 ST 5%（legacy），之后 ST 与非 ST 同 10%；
 * 非主板 ST 不受该变更影响。创业板注册制改革（2020-08-24）前创业板与主板
 * 同为 ±10%（上游 GEM_20PCT_LIMIT_START_DATE 回溯口径）。
 *
 * <p>注册制新股上市初期「无涨跌幅限制」窗口（上游 no_limit_window_days 族）：
 * 沪深主板 2023-02-17 起、创业板 2020-08-24 起、科创板 2019-07-22 起
 * 上市前 5 个交易日；北交所 2021-11-15 起仅上市首日。改革前老股不适用。
 */
public final class PriceLimits {

    public static final LocalDate MAIN_BOARD_ST_LIMIT_CHANGE_DATE = LocalDate.of(2026, 7, 6);
    /** 创业板注册制改革首日：此前创业板与主板同为 ±10%，当日起 ±20%。 */
    public static final LocalDate GEM_20PCT_LIMIT_START_DATE = LocalDate.of(2020, 8, 24);

    public static final double MAIN_BOARD_LIMIT = 0.10;
    public static final double LEGACY_MAIN_BOARD_ST_LIMIT = 0.05;
    public static final double GROWTH_BOARD_LIMIT = 0.20;
    public static final double BEIJING_BOARD_LIMIT = 0.30;

    /** 注册制新股无涨跌幅窗口交易日数（沪深主板/创业板/科创板）。 */
    public static final int NO_LIMIT_WINDOW_TRADING_DAYS = 5;
    /** 北交所仅上市首日。 */
    public static final int NO_LIMIT_WINDOW_TRADING_DAYS_BJ = 1;

    private static final LocalDate MAIN_BOARD_REGISTRATION_DATE = LocalDate.of(2023, 2, 17);
    private static final LocalDate GEM_REGISTRATION_DATE = LocalDate.of(2020, 8, 24);
    private static final LocalDate STAR_REGISTRATION_DATE = LocalDate.of(2019, 7, 22);
    private static final LocalDate BJ_OPENING_DATE = LocalDate.of(2021, 11, 15);

    /** 创业板前缀族（TSP _GEM_PREFIXES；302 为注册制新增段）。 */
    private static final String[] GEM_PREFIXES = {"300", "301", "302"};

    private PriceLimits() {
    }

    /** 名称是否含风险警示（ST）标记。 */
    public static boolean isRiskWarningName(String name) {
        return name != null && name.toUpperCase().contains("ST");
    }

    /** 是否创业板（非北交所且 300/301/302 前缀；TSP _is_gem）。 */
    public static boolean isGem(String symbol) {
        return !symbol.endsWith(".BJ") && startsWithAny(symbol, GEM_PREFIXES);
    }

    /** 板块基础涨跌幅。 */
    public static double boardLimitPct(String symbol) {
        if (symbol.endsWith(".BJ")) {
            return BEIJING_BOARD_LIMIT;
        }
        if (isGem(symbol) || symbol.startsWith("688") || symbol.startsWith("689")) {
            return GROWTH_BOARD_LIMIT;
        }
        return MAIN_BOARD_LIMIT;
    }

    /** 上市初期无涨跌幅限制的交易日窗口数；0 = 不适用（老股/无上市日）。 */
    public static int noLimitWindowDays(String symbol, LocalDate listingDate) {
        if (listingDate == null) {
            return 0;
        }
        if (symbol.endsWith(".BJ")) {
            return listingDate.isBefore(BJ_OPENING_DATE) ? 0 : NO_LIMIT_WINDOW_TRADING_DAYS_BJ;
        }
        if (isGem(symbol)) {
            return listingDate.isBefore(GEM_REGISTRATION_DATE) ? 0 : NO_LIMIT_WINDOW_TRADING_DAYS;
        }
        if (symbol.startsWith("688") || symbol.startsWith("689")) {
            return listingDate.isBefore(STAR_REGISTRATION_DATE) ? 0 : NO_LIMIT_WINDOW_TRADING_DAYS;
        }
        return listingDate.isBefore(MAIN_BOARD_REGISTRATION_DATE) ? 0 : NO_LIMIT_WINDOW_TRADING_DAYS;
    }

    /**
     * trade_date 是否落在上市初期无涨跌幅窗口内（上游 is_no_limit_day）。
     *
     * @param dayRank 该 symbol 日K按日期升序的序号（上市首日 = 1；上游 day_rank 精确门控）；
     *                null 时不做序号门控（实时路径近似语义）
     */
    public static boolean isNoLimitDay(String symbol, LocalDate listingDate,
                                       LocalDate tradeDate, Integer dayRank) {
        int days = noLimitWindowDays(symbol, listingDate);
        if (days == 0 || listingDate == null || tradeDate.isBefore(listingDate)) {
            return false;
        }
        // 窗口按交易日数判定（day_rank 精确路径）；上游近似路径的日历天边际
        // （15/3 天）仅用于无历史序列的实时场景，本仓读取侧必有历史行，不引入近似。
        return dayRank == null || dayRank <= days;
    }

    /** 生效涨跌幅（含主板 ST 历史口径切换 + 创业板 2020-08-24 前回溯 10%）。 */
    public static double priceLimitPct(String symbol, LocalDate tradeDate, boolean isRiskWarning) {
        double base = boardLimitPct(symbol);
        if (isGem(symbol) && tradeDate.isBefore(GEM_20PCT_LIMIT_START_DATE)) {
            base = MAIN_BOARD_LIMIT;
        }
        if (base == MAIN_BOARD_LIMIT && isRiskWarning
                && tradeDate.isBefore(MAIN_BOARD_ST_LIMIT_CHANGE_DATE)) {
            return LEGACY_MAIN_BOARD_ST_LIMIT;
        }
        return base;
    }

    /**
     * 涨停/跌停价（整数分半进位）。
     * 与 TSP 口径一致：prev 转整数分（floor(prev×100+0.5)），
     * 乘 round((1±pct)×100) 后按分半进位取整再回元。
     */
    public static double limitPrice(double previous, double limitPct, boolean up) {
        int sign = up ? 1 : -1;
        long numerator = Math.round((1 + sign * limitPct) * 100);
        long cents = (long) Math.floor(previous * 100 + 0.5);
        return ((cents * numerator + 50) / 100) / 100.0;
    }

    private static boolean startsWithAny(String symbol, String[] prefixes) {
        for (String prefix : prefixes) {
            if (symbol.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
