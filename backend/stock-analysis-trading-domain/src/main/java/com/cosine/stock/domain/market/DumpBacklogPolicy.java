package com.cosine.stock.domain.market;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.function.Predicate;

/**
 * 全市场 dump 落后策略（票13，endpoints-market-dumps.md 避错要点）：
 * 本地数据落后 ≤7 个交易日时，daily-k-10d（近 10 交易日增量）可完全覆盖缺口 → 增量对账；
 * 落后 >7 个交易日时增量不能覆盖 → 走 daily-k 全量重建（冷启动亦为全量）。
 *
 * <p>交易日口径：默认周一至周五近似（节假日未剔除，7 日阈值留有裕量——
 * 周末近似只会高估落后天数，方向是安全侧：多走全量、绝不漏数据）；
 * 已有精确交易日历时可注入 {@link Predicate} 覆盖。
 */
public final class DumpBacklogPolicy {

    /** 全量覆盖阈值（交易日）：落后超过该值走全量。 */
    public static final int FULL_THRESHOLD_TRADING_DAYS = 7;

    public enum Plan {
        /** 全量对账：daily-k（全市场 ~10 年日K dump）。 */
        FULL_RECONCILE("daily-k"),
        /** 增量对账：daily-k-10d（近 10 个交易日 dump）。 */
        INCREMENTAL_10D("daily-k-10d");

        private final String dumpType;

        Plan(String dumpType) {
            this.dumpType = dumpType;
        }

        /** fuyao dump 通道类型名（/api/dump/market-dumps/{type}/download-url）。 */
        public String dumpType() {
            return dumpType;
        }
    }

    private DumpBacklogPolicy() {
    }

    /**
     * @param latestLocalTradeDate 本地最新交易日（无本地数据时 null → 冷启动全量）
     * @param today                今天（建议北京墙钟日期）
     */
    public static Plan plan(LocalDate latestLocalTradeDate, LocalDate today) {
        return plan(latestLocalTradeDate, today, DumpBacklogPolicy::isWeekday);
    }

    /** 可注入精确交易日历的重载（如后续接入节假日探针）。 */
    public static Plan plan(LocalDate latestLocalTradeDate, LocalDate today,
                            Predicate<LocalDate> isTradingDay) {
        if (latestLocalTradeDate == null) {
            // 无本地数据：冷启动全量
            return Plan.FULL_RECONCILE;
        }
        if (!latestLocalTradeDate.isBefore(today)) {
            // 本地已是最新（或超前）：日常增量对账即可
            return Plan.INCREMENTAL_10D;
        }
        return countTradingDaysAfter(latestLocalTradeDate, today, isTradingDay)
                > FULL_THRESHOLD_TRADING_DAYS ? Plan.FULL_RECONCILE : Plan.INCREMENTAL_10D;
    }

    /** (latest, today] 闭开区间的交易日数（latest 当日不计入——它已有数据）。 */
    static int countTradingDaysAfter(LocalDate latest, LocalDate today,
                                     Predicate<LocalDate> isTradingDay) {
        int count = 0;
        for (LocalDate d = latest.plusDays(1); !d.isAfter(today); d = d.plusDays(1)) {
            if (isTradingDay.test(d)) {
                count++;
            }
        }
        return count;
    }

    static boolean isWeekday(LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
    }
}
