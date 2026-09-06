package com.cosine.stock.domain.market;

import java.time.LocalDate;

/**
 * A 股涨跌停价规则（移植自 TSP price_limits.py，整数分半进位口径）。
 *
 * 板块规则：主板 10%；创业板/科创板 20%；北交所 30%。
 * 历史口径：2026-07-06 前主板 ST 5%（legacy），之后 ST 与非 ST 同 10%；
 * 非主板 ST 不受该变更影响。
 */
public final class PriceLimits {

    public static final LocalDate MAIN_BOARD_ST_LIMIT_CHANGE_DATE = LocalDate.of(2026, 7, 6);

    public static final double MAIN_BOARD_LIMIT = 0.10;
    public static final double LEGACY_MAIN_BOARD_ST_LIMIT = 0.05;
    public static final double GROWTH_BOARD_LIMIT = 0.20;
    public static final double BEIJING_BOARD_LIMIT = 0.30;

    private PriceLimits() {
    }

    /** 名称是否含风险警示（ST）标记。 */
    public static boolean isRiskWarningName(String name) {
        return name != null && name.toUpperCase().contains("ST");
    }

    /** 板块基础涨跌幅。 */
    public static double boardLimitPct(String symbol) {
        if (symbol.endsWith(".BJ")) {
            return BEIJING_BOARD_LIMIT;
        }
        if (symbol.startsWith("300") || symbol.startsWith("301")
                || symbol.startsWith("688") || symbol.startsWith("689")) {
            return GROWTH_BOARD_LIMIT;
        }
        return MAIN_BOARD_LIMIT;
    }

    /** 生效涨跌幅（含主板 ST 历史口径切换）。 */
    public static double priceLimitPct(String symbol, LocalDate tradeDate, boolean isRiskWarning) {
        double base = boardLimitPct(symbol);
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
}
