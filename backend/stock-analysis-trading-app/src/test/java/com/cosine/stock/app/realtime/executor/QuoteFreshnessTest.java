package com.cosine.stock.app.realtime.executor;

import com.cosine.stock.domain.market.MarketSessions;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 行级行情新鲜度判定矩阵（M148，上游 quote_freshness.py 状态机直移）：判定次序、
 * max_age 口径、非竞价时段参考时点、future 容差。
 *
 * <p>固定时点：2026-11-27（周五）10:00 北京——连续竞价内，便于区分 live/delayed；
 * 其余用例只挪时分。
 */
class QuoteFreshnessTest {

    private static final ZonedDateTime NOW = ZonedDateTime.of(
            LocalDate.of(2026, 11, 27), LocalTime.of(10, 0), MarketSessions.CN_TZ);

    private static QuoteFreshness freshness(ZonedDateTime now, Boolean trading, boolean enabled,
                                           long intervalSec) {
        return new QuoteFreshness(now, trading, enabled, false, intervalSec);
    }

    private static String state(Map<String, Object> described) {
        return String.valueOf(described.get("state"));
    }

    private static long millis(ZonedDateTime at) {
        return at.toInstant().toEpochMilli();
    }

    @Test
    void liveWhenFreshInsideContinuousSession() {
        Map<String, Object> d = freshness(NOW, true, true, 10)
                .describe(null, millis(NOW.minusSeconds(10)), 100.0, false);
        assertThat(state(d)).isEqualTo(QuoteFreshness.LIVE);
        assertThat(d.get("message")).isEqualTo("实时行情");
        assertThat(d.get("data_date")).isEqualTo("2026-11-27");
        assertThat(d.get("quote_ts")).isEqualTo(millis(NOW.minusSeconds(10)));
        assertThat(d.get("checked_at")).isEqualTo(millis(NOW));
        // max_age = max(90s, 3×10s) = 90s
        assertThat(d.get("max_age_ms")).isEqualTo(90_000L);
    }

    @Test
    void delayedWhenOlderThanMaxAge() {
        // interval=60 → max_age = max(90s, 180s) = 180s；120s 仍新鲜、200s 延迟
        QuoteFreshness f = freshness(NOW, true, true, 60);
        assertThat(f.maxAgeMs()).isEqualTo(180_000L);
        assertThat(state(f.describe(null, millis(NOW.minusSeconds(120)), 100.0, false)))
                .isEqualTo(QuoteFreshness.LIVE);
        Map<String, Object> delayed =
                f.describe(null, millis(NOW.minusSeconds(200)), 100.0, false);
        assertThat(state(delayed)).isEqualTo(QuoteFreshness.DELAYED);
        assertThat(String.valueOf(delayed.get("message"))).contains("行情更新延迟");
    }

    @Test
    void staleWhenDataDateBeforeToday() {
        Map<String, Object> d = freshness(NOW, true, true, 10)
                .describe("2026-11-26", null, 100.0, false);
        assertThat(state(d)).isEqualTo(QuoteFreshness.STALE);
        assertThat(String.valueOf(d.get("message"))).contains("行情已过期");
    }

    @Test
    void missingWhenPriceAbsentOrNonPositive() {
        QuoteFreshness f = freshness(NOW, true, true, 10);
        assertThat(state(f.describe("2026-11-27", millis(NOW), null, false)))
                .isEqualTo(QuoteFreshness.MISSING);
        assertThat(state(f.describe("2026-11-27", millis(NOW), 0.0, false)))
                .isEqualTo(QuoteFreshness.MISSING);
        assertThat(state(f.describe("2026-11-27", millis(NOW), Double.NaN, false)))
                .isEqualTo(QuoteFreshness.MISSING);
    }

    @Test
    void historicalBeforeOpenOrOnNonTradingDayOrForDailyFallback() {
        // 09:00 未开盘（时间戳随之为 08:59:50，避免落进「未来时间」分支）
        ZonedDateTime beforeOpen = NOW.withHour(9).withMinute(0);
        assertThat(state(freshness(beforeOpen, true, true, 10)
                .describe(null, millis(beforeOpen.minusSeconds(10)), 100.0, false)))
                .isEqualTo(QuoteFreshness.HISTORICAL);
        // 探针判非交易日
        assertThat(state(freshness(NOW, false, true, 10)
                .describe(null, millis(NOW.minusSeconds(10)), 100.0, false)))
                .isEqualTo(QuoteFreshness.HISTORICAL);
        // 周末近似（探针未知 + 周六）
        ZonedDateTime saturday = NOW.plusDays(1);
        assertThat(state(freshness(saturday, null, true, 10)
                .describe(null, millis(saturday.minusSeconds(10)), 100.0, false)))
                .isEqualTo(QuoteFreshness.HISTORICAL);
        // 日K补齐面：显式 historical 永不判 live
        assertThat(state(freshness(NOW, true, true, 10)
                .describe("2026-11-26", null, 100.0, true)))
                .isEqualTo(QuoteFreshness.HISTORICAL);
    }

    @Test
    void unknownForFutureTimestampOrMissingStamp() {
        QuoteFreshness f = freshness(NOW, true, true, 10);
        // 未来 120s 之外 → 时间异常
        Map<String, Object> future = f.describe(null, millis(NOW.plusSeconds(120)), 100.0, false);
        assertThat(state(future)).isEqualTo(QuoteFreshness.UNKNOWN);
        assertThat(String.valueOf(future.get("message"))).contains("行情时间异常");
        // 当日但无时间戳 → 无法确认实时性
        Map<String, Object> noStamp = f.describe("2026-11-27", null, 100.0, false);
        assertThat(state(noStamp)).isEqualTo(QuoteFreshness.UNKNOWN);
        assertThat(String.valueOf(noStamp.get("message"))).contains("缺少行情时间");
    }

    @Test
    void disabledWhenRealtimeOff() {
        Map<String, Object> d = freshness(NOW, true, false, 10)
                .describe(null, millis(NOW.minusSeconds(10)), 100.0, false);
        assertThat(state(d)).isEqualTo(QuoteFreshness.DISABLED);
        assertThat(String.valueOf(d.get("message"))).contains("实时行情未开启");
    }

    @Test
    void lunchBreakUsesSessionEndAsReference() {
        // 12:00 午休：参考时点取 11:30——11:29 的行情仍算新鲜（休盘 historical），
        // 11:00 的行情（30 分钟前）判延迟
        ZonedDateTime lunch = NOW.withHour(12).withMinute(0);
        QuoteFreshness f = freshness(lunch, true, true, 10);
        Map<String, Object> justBefore =
                f.describe(null, millis(NOW.withHour(11).withMinute(29)), 100.0, false);
        assertThat(state(justBefore)).isEqualTo(QuoteFreshness.HISTORICAL);
        assertThat(justBefore.get("message")).isEqualTo("休盘行情，按最后有效时间显示");
        assertThat(state(f.describe(null, millis(NOW.withHour(11)), 100.0, false)))
                .isEqualTo(QuoteFreshness.DELAYED);
    }

    @Test
    void afterCloseUsesCloseAsReference() {
        ZonedDateTime afterClose = NOW.withHour(15).withMinute(30);
        QuoteFreshness f = freshness(afterClose, true, true, 10);
        assertThat(state(f.describe(null, millis(NOW.withHour(15)), 100.0, false)))
                .isEqualTo(QuoteFreshness.HISTORICAL);
        assertThat(state(f.describe(null, millis(NOW.withHour(14)), 100.0, false)))
                .isEqualTo(QuoteFreshness.DELAYED);
    }
}
