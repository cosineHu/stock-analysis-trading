package com.cosine.stock.app.monitor;

import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.Set;

import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M137：includesToday 周末/休市闸的<b>判定次序</b>锁（上游 abnormal_moves.py:209-211）。
 *
 * <p>缺陷背景：原实现 {@code asOf.isBefore(today)} 先短路返回 false，周末/节假日
 * （asOf=最近交易日 &lt; today）恰落入该分支 → rtDelta 叠 livePct → 上一交易日的
 * 涨跌在 deviate 窗口里<b>算两遍</b>（该涨跌已是窗口末根并计入 stat.value()）。
 * JVM 跨周末持有 SnapshotCache（无 TTL）时必现，正是上游注释「再叠一次就是把
 * 最近交易日涨跌算两遍」修掉的形态。
 *
 * <p>正确次序：非交易日（周末 / 日历休市日）先判 → true（不叠）；交易日分支才看
 * asOf 是否落后（落后且今日开市 → false → 叠实时）。
 */
class AbnormalIncludesTodayGateTest {

    /** 2026-11-20 周五（交易日）、21 周六、22 周日、23 周一（交易日，本批实证 as_of）。 */
    static final LocalDate FRI = LocalDate.of(2026, 11, 20);
    static final LocalDate MON = LocalDate.of(2026, 11, 23);

    @TempDir
    Path dir;

    private static TradingCalendar calendar(LocalDate... days) {
        Set<LocalDate> set = Set.of(days);
        return () -> Optional.of(set);
    }

    private AbnormalViewExe exeAt(String cnLocalDateTime) {
        // 北京时区墙钟固定（cnToday 按 CN_TZ 取当日在墙钟上稳定）
        ZoneId cn = ZoneId.of("Asia/Shanghai");
        Clock fixed = Clock.fixed(java.time.LocalDateTime.parse(cnLocalDateTime)
                .atZone(cn).toInstant(), cn);
        ParquetEnrichedRepository enriched = new ParquetEnrichedRepository(dir.toString());
        ParquetInstrumentsRepository instruments = new ParquetInstrumentsRepository(dir.toString());
        return new AbnormalViewExe(enriched, null, null, instruments, fixed, calendar(FRI, MON));
    }

    @Test
    void saturdayWithStaleFridayAsOfReturnsTrue_noDoubleCount() {
        // 周六 10:00 北京时间，asOf=周五：窗口已含周五涨跌（末根）——不得再叠
        AbnormalViewExe sat = exeAt("2026-11-21T10:00:00");
        assertThat(sat.includesTodayGate(FRI)).isTrue();
    }

    @Test
    void sundayAlsoReturnsTrue() {
        AbnormalViewExe sun = exeAt("2026-11-22T10:00:00");
        assertThat(sun.includesTodayGate(FRI)).isTrue();
    }

    @Test
    void calendarHolidayOnWeekdayReturnsTrue() {
        // 2026-10-02 为日历休市日（非周末）——只有日历探针能识别的形态
        AbnormalViewExe holiday = exeAt("2026-10-02T10:00:00");
        assertThat(holiday.includesTodayGate(LocalDate.of(2026, 10, 1))).isTrue();
    }

    @Test
    void tradingDayWithStaleAsOfReturnsFalse_stackLive() {
        // 周一开市，asOf=上周五（缓存落后且今日开市）→ 叠实时（上游 includes_today=False）
        AbnormalViewExe mon = exeAt("2026-11-23T10:00:00");
        assertThat(mon.includesTodayGate(FRI)).isFalse();
    }

    @Test
    void tradingDayWithSameDayAsOfReturnsTrue() {
        AbnormalViewExe mon = exeAt("2026-11-23T10:00:00");
        assertThat(mon.includesTodayGate(MON)).isTrue();
    }

    @Test
    void nullAsOfReturnsFalse() {
        AbnormalViewExe sat = exeAt("2026-11-21T10:00:00");
        assertThat(sat.includesTodayGate(null)).isFalse();
    }

    @Test
    void calendarUnavailableFallsBackToWeekendShortCircuit() {
        // 日历不可用（Optional.empty）→ 退化为周末短路（登记差异，交易日按开市处理）
        ParquetEnrichedRepository enriched = new ParquetEnrichedRepository(dir.toString());
        ParquetInstrumentsRepository instruments = new ParquetInstrumentsRepository(dir.toString());
        ZoneId cn = ZoneId.of("Asia/Shanghai");
        Clock satClock = Clock.fixed(java.time.LocalDateTime.parse("2026-11-21T10:00:00")
                .atZone(cn).toInstant(), cn);
        AbnormalViewExe noCal = new AbnormalViewExe(enriched, null, null, instruments,
                satClock, () -> Optional.empty());
        assertThat(noCal.includesTodayGate(FRI)).isTrue();    // 周六仍拦
        Clock monClock = Clock.fixed(java.time.LocalDateTime.parse("2026-11-23T10:00:00")
                .atZone(cn).toInstant(), cn);
        AbnormalViewExe noCalMon = new AbnormalViewExe(enriched, null, null, instruments,
                monClock, () -> Optional.empty());
        assertThat(noCalMon.includesTodayGate(FRI)).isFalse(); // 周一按开市→叠
    }

    @Test
    void fridayClockOnTradingFridayStaysFalseForStaleAsOf() {
        // 交易日当天（周五 10:00），asOf=上周四（更早交易日）→ 叠实时
        AbnormalViewExe fri = exeAt("2026-11-20T10:00:00");
        assertThat(fri.includesTodayGate(LocalDate.of(2026, 11, 19))).isFalse();
    }
}
