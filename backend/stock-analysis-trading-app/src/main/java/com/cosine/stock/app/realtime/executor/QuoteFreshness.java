package com.cosine.stock.app.realtime.executor;

import com.cosine.stock.domain.market.MarketSessions;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 行级行情新鲜度判定（M148，上游 {@code services/quote_freshness.py} 直移）：
 * 给 API 读取方一行「这条报价是什么状态、为什么」的自述，<b>永不取数、不改数据</b>。
 *
 * <p>状态机（判定次序即上游次序，前一条命中即返回）：
 * <ol>
 *   <li>{@code missing} —— 价格缺失/非有限/非正（「暂无可用行情」）；</li>
 *   <li>{@code unknown} —— 行情时间在未来 60s 之外（「行情时间异常」）；</li>
 *   <li>{@code historical} —— 显式历史面 / 非交易日 / 未到 09:30（「按实际数据日期显示」）；</li>
 *   <li>{@code stale} —— 数据日期早于今天（「行情已过期，保留最近有效数据」）；</li>
 *   <li>{@code unknown} —— 数据日期晚于今天（「行情日期异常」）；</li>
 *   <li>{@code historical} —— 日K补齐数据（「尚未取得实时行情」）；</li>
 *   <li>{@code paused} / {@code disabled} —— 实时面暂停 / 未开启；</li>
 *   <li>{@code unknown} —— 当日数据缺行情时间；</li>
 *   <li>{@code delayed} —— 距参考时点超过 max_age（「行情更新延迟」）；</li>
 *   <li>{@code live} —— 连续竞价内且新鲜；非竞价时段回落 {@code historical}（休盘）。</li>
 * </ol>
 *
 * <p>{@code max_age_ms = max(90_000, interval_sec × 3_000)}（上游同式：容忍三个轮询
 * 周期，且不低于 90s）。判定用的「参考时点」在非竞价时段取 11:30 / 15:00（上游同式：
 * 午休与收盘后不应因时间流逝把最后一段有效行情判成延迟）。
 */
public final class QuoteFreshness {

    public static final String MISSING = "missing";
    public static final String UNKNOWN = "unknown";
    public static final String HISTORICAL = "historical";
    public static final String STALE = "stale";
    public static final String PAUSED = "paused";
    public static final String DISABLED = "disabled";
    public static final String DELAYED = "delayed";
    public static final String LIVE = "live";

    /** 未来时间容差（超过即判时间异常）：60s（上游同式）。 */
    private static final long FUTURE_TOLERANCE_SEC = 60L;
    private static final long MIN_MAX_AGE_MS = 90_000L;

    private final ZonedDateTime now;
    /** 交易日判定：TRUE/FALSE 来自探针，null = 未知（退化为「周一至周五」）。 */
    private final Boolean trading;
    private final boolean enabled;
    private final boolean paused;
    private final long maxAgeMs;

    public QuoteFreshness(ZonedDateTime now, Boolean trading, boolean enabled,
                          boolean paused, long intervalSec) {
        this.now = now.withZoneSameInstant(MarketSessions.CN_TZ).withNano(0);
        this.trading = trading;
        this.enabled = enabled;
        this.paused = paused;
        this.maxAgeMs = Math.max(MIN_MAX_AGE_MS, Math.max(1, intervalSec) * 3_000L);
    }

    /** 生产入口：时钟 + 实时面状态（enabled/interval 由 {@code QuoteSurfaceState} 供）。 */
    public static QuoteFreshness at(Clock clock, Boolean trading, boolean enabled,
                                    long intervalSec) {
        return new QuoteFreshness(ZonedDateTime.ofInstant(clock.instant(), MarketSessions.CN_TZ),
                trading, enabled, false, intervalSec);
    }

    /** 判定时长上限（ms；测试与契约自述共用）。 */
    public long maxAgeMs() {
        return maxAgeMs;
    }

    /**
     * 单行新鲜度自述。
     *
     * @param dataDate     行自带数据日期（{@code yyyy-MM-dd}，可 null；有 quoteTs 时以它为准）
     * @param quoteTsMillis 行情时间戳（epoch ms；null/非正 = 缺时间戳）
     * @param price        当前价（null/非有限/非正 → missing）
     * @param historical   调用面是否本就是历史面（日K补齐等）
     */
    public Map<String, Object> describe(String dataDate, Long quoteTsMillis, Double price,
                                        boolean historical) {
        String date = dataDate == null ? null : dataDate.length() > 10
                ? dataDate.substring(0, 10) : dataDate;
        Long stamp = null;
        ZonedDateTime quoteAt = null;
        if (quoteTsMillis != null && quoteTsMillis > 0) {
            try {
                quoteAt = ZonedDateTime.ofInstant(
                        Instant.ofEpochMilli(quoteTsMillis), MarketSessions.CN_TZ);
                stamp = quoteTsMillis;
                date = quoteAt.toLocalDate().toString();
            } catch (RuntimeException e) {
                quoteAt = null;   // 时间戳越界：按缺时间戳处理（上游 OverflowError 同口径）
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data_date", date);
        out.put("quote_ts", stamp);
        out.put("checked_at", now.toInstant().toEpochMilli());
        out.put("max_age_ms", maxAgeMs);

        boolean priceValid = price != null && Double.isFinite(price) && price > 0;
        if (!priceValid) {
            return state(out, MISSING, "暂无可用行情，请检查数据源或稍后重试");
        }
        if (quoteAt != null && quoteAt.isAfter(now.plusSeconds(FUTURE_TOLERANCE_SEC))) {
            return state(out, UNKNOWN, "行情时间异常，请检查数据源时间");
        }
        LocalDate today = now.toLocalDate();
        LocalTime clock = now.toLocalTime();
        boolean tradingDay = !Boolean.FALSE.equals(trading) && now.getDayOfWeek().getValue() <= 5;
        if (historical || !tradingDay || clock.isBefore(LocalTime.of(9, 30))) {
            return state(out, HISTORICAL, "历史行情，按实际数据日期显示");
        }
        if (date == null || date.compareTo(today.toString()) < 0) {
            return state(out, STALE,
                    "行情已过期，保留最近有效数据；请检查连接及所选源对该标的的支持范围");
        }
        if (date.compareTo(today.toString()) > 0) {
            return state(out, UNKNOWN, "行情日期异常，请检查数据源");
        }
        if (paused) {
            return state(out, PAUSED, "实时行情暂时暂停，保留最近有效数据");
        }
        if (!enabled) {
            return state(out, DISABLED, "实时行情未开启，保留最近有效数据");
        }
        if (stamp == null) {
            return state(out, UNKNOWN, "当日数据缺少行情时间，无法确认实时性");
        }
        boolean active = clock.isBefore(LocalTime.of(11, 30))
                || (!clock.isBefore(LocalTime.of(13, 0)) && clock.isBefore(LocalTime.of(15, 0)));
        ZonedDateTime reference = active ? now : ZonedDateTime.of(today,
                clock.isBefore(LocalTime.of(13, 0)) ? LocalTime.of(11, 30) : LocalTime.of(15, 0),
                MarketSessions.CN_TZ);
        if (reference.toInstant().toEpochMilli() - stamp > maxAgeMs) {
            return state(out, DELAYED, "行情更新延迟，保留最近有效数据，请检查数据源与连接");
        }
        return active ? state(out, LIVE, "实时行情")
                : state(out, HISTORICAL, "休盘行情，按最后有效时间显示");
    }

    private static Map<String, Object> state(Map<String, Object> out, String state,
                                             String message) {
        out.put("state", state);
        out.put("message", message);
        return out;
    }
}
