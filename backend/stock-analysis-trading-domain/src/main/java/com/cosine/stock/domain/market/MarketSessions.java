package com.cosine.stock.domain.market;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * A 股市场时段工具 —— 固定北京时间（移植自 TSP market_time.py）。
 *
 * 服务器本地时区不可靠（容器默认 UTC），交易时段判断必须显式使用北京时间，
 * 否则轮询窗口与真实交易时段完全错开（北京 9:15-15:05 = UTC 1:15-7:05）。
 *
 * 时段：盘前 → 上午连续竞价 9:30-11:30 → 午休 → 下午连续竞价 13:00-15:00 → 盘后。
 * 端点含边界（与 TSP {@code <=} 口径一致）。
 */
public final class MarketSessions {

    public static final ZoneId CN_TZ = ZoneId.of("Asia/Shanghai");

    /** A 股每日交易总分钟数：240 */
    public static final double TRADING_TOTAL_MINUTES = 240.0;

    private static final LocalTime MORNING_START = LocalTime.of(9, 30);
    private static final LocalTime MORNING_END = LocalTime.of(11, 30);
    private static final LocalTime AFTERNOON_START = LocalTime.of(13, 0);
    private static final LocalTime AFTERNOON_END = LocalTime.of(15, 0);

    private MarketSessions() {
    }

    public static ZonedDateTime cnNow() {
        return ZonedDateTime.now(CN_TZ);
    }

    public static LocalDate cnToday() {
        return LocalDate.now(CN_TZ);
    }

    public static MarketSession classify(ZonedDateTime beijing) {
        LocalTime t = beijing.toLocalTime();
        if (t.isBefore(MORNING_START)) {
            return MarketSession.PRE_MARKET;
        }
        if (t.isBefore(MORNING_END) || t.equals(MORNING_END)) {
            return MarketSession.CONTINUOUS_MORNING;
        }
        if (t.isBefore(AFTERNOON_START)) {
            return MarketSession.LUNCH_BREAK;
        }
        if (t.isBefore(AFTERNOON_END) || t.equals(AFTERNOON_END)) {
            return MarketSession.CONTINUOUS_AFTERNOON;
        }
        return MarketSession.AFTER_CLOSE;
    }

    /** 连续竞价时段且为工作日（周几近似，节假日剔除交给交易日探针）。 */
    public static boolean isContinuousSession(ZonedDateTime beijing) {
        if (beijing.getDayOfWeek().getValue() >= 6) {
            return false;
        }
        MarketSession session = classify(beijing);
        return session == MarketSession.CONTINUOUS_MORNING
                || session == MarketSession.CONTINUOUS_AFTERNOON;
    }

    /**
     * 集合竞价窗口（工作日 09:15–09:30，含左界不含右界）：行情轮询的竞价节拍
     * 窗口（票 M3-05 审查收口——连续竞价门控不含此窗会让竞价落定专项轮在
     * 生产驱动点上不可达）。监控竞价窗口配置（app.screener.ladder.auction-*）
     * 的默认值与本窗口一致。
     */
    public static boolean isCallAuctionSession(ZonedDateTime beijing) {
        if (beijing.getDayOfWeek().getValue() >= 6) {
            return false;
        }
        LocalTime time = beijing.toLocalTime();
        return !time.isBefore(LocalTime.of(9, 15)) && time.isBefore(LocalTime.of(9, 30));
    }

    /**
     * 当日已交易分钟数（0~240）。
     * 盘前 = 0；午休 = 120（保持上午累计）；收盘后 = 240；
     * 非交易日（周末）= 240，避免量比被折算成 0。
     */
    public static double tradingMinutesElapsed(ZonedDateTime beijing) {
        if (beijing.getDayOfWeek().getValue() >= 6) {
            return TRADING_TOTAL_MINUTES;
        }
        LocalTime t = beijing.toLocalTime();
        if (t.isBefore(MORNING_START)) {
            return 0.0;
        }
        if (t.isBefore(MORNING_END) || t.equals(MORNING_END)) {
            return minutesSince(t, MORNING_START);
        }
        if (t.isBefore(AFTERNOON_START)) {
            return 120.0;
        }
        if (t.isBefore(AFTERNOON_END) || t.equals(AFTERNOON_END)) {
            return 120.0 + minutesSince(t, AFTERNOON_START);
        }
        return TRADING_TOTAL_MINUTES;
    }

    /** 当前已交易分钟数（基于北京时钟，优先用行情时间戳版本）。 */
    public static double tradingMinutesElapsed(Clock clock) {
        return tradingMinutesElapsed(ZonedDateTime.now(clock));
    }

    private static double minutesSince(LocalTime t, LocalTime start) {
        return (t.toSecondOfDay() - start.toSecondOfDay()) / 60.0;
    }
}
