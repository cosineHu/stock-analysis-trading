package com.cosine.stock.app.event;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.event.EventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 事件日历聚合单测（票 M8-01）：窗口规则（交易日精确回推/日历缺自然日近似+标注/
 * id 稳定）、manual 合并、风向标三态（无 key/上游空/成功）。EventRepository
 * 走最小桩（manual 聚合面）。
 */
class EventCalendarQryExeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 固定 2026-09 的周一到周五为交易日（窗口回推可精确断言）。 */
    private static TradingCalendar fixedCalendar(boolean available) {
        Set<LocalDate> days = available
                ? Stream.iterate(LocalDate.of(2026, 1, 1), d -> d.plusDays(1))
                        .limit(365)
                        .filter(d -> d.getDayOfWeek().getValue() <= 5)
                        .collect(Collectors.toSet())
                : null;
        return () -> Optional.ofNullable(days);
    }

    /** manual 桩：预置一条手工事件（跨 10 月窗口）。 */
    private static EventRepository repoWithManual() {
        return new EventRepository(null) {
            @Override
            public List<EventRow> findManualOverlapping(LocalDate start, LocalDate end) {
                return List.of(new EventRow("manual-abc123", "manual", "FOMC 议息（示例录入）",
                        LocalDate.of(2026, 9, 16), LocalDate.of(2026, 9, 17),
                        "美联储", "manual", "以官方公布为准", 1L,
                        Instant.parse("2026-09-10T00:00:00Z")));
            }

            @Override
            public Optional<EventRow> findById(String id) {
                return Optional.empty();   // 规则 id 兜底路径直测（manual 面 only here）
            }
        };
    }

    private static FuyaoClient fuyaoReturning(Object node) {
        return new FuyaoClient(null, null) {
            @Override
            public Optional<JsonNode> shortTermBenchmark(String apiKey) {
                try {
                    return node == null ? Optional.empty()
                            : Optional.of(JSON.readTree(String.valueOf(node)));
                } catch (Exception e) {
                    return Optional.empty();
                }
            }
        };
    }

    private EventCalendarQryExe exe(TradingCalendar calendar, FuyaoClient fuyao,
                                    String key) {
        return new EventCalendarQryExe(repoWithManual(), calendar, fuyao,
                key == null ? FuyaoKeyResolver.fixed(null, null) : FuyaoKeyResolver.fixed(key, FuyaoKeyResolver.SOURCE_USER));
    }

    @Test
    void ruleWindowsGeneratedWithStableIdsAndSortedMerge() {
        EventCalendarQryExe exe = exe(fixedCalendar(true), fuyaoReturning(null),
                "k");
        EventCalendarQryExe.CalendarView view =
                exe.calendar(LocalDate.of(2026, 8, 1), LocalDate.of(2026, 11, 30));
        List<String> ids = view.events().stream().map(EventCalendarQryExe.CalendarEvent::id).toList();
        assertThat(ids).as("窗口规则 id 稳定形态").contains("ew-2026-8", "ew-2026-10");
        assertThat(ids).as("manual 合并在列").contains("manual-abc123");
        assertThat(view.events()).as("按开始日升序").isSortedAccordingTo(
                Comparator.comparing(EventCalendarQryExe.CalendarEvent::start));
        assertThat(view.start()).isEqualTo("2026-08-01");
        assertThat(view.end()).isEqualTo("2026-11-30");
    }

    @Test
    void windowStartBacksOffExactly15TradingDaysWhenCalendarAvailable() {
        EventCalendarQryExe exe = exe(fixedCalendar(true), fuyaoReturning(null),
                "k");
        EventCalendarQryExe.CalendarEvent q3 = exe.calendar(
                        LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31))
                .events().stream()
                .filter(e -> "ew-2026-10".equals(e.id()))
                .findFirst().orElseThrow();
        assertThat(q3.end()).isEqualTo("2026-10-31");
        // 10-31 是周六（固定日历非交易日）→ 回推 15 个交易日；断言起点为工作日且窗口 ≈3 周
        LocalDate start = LocalDate.parse(q3.start());
        assertThat(start.getDayOfWeek().getValue()).isLessThanOrEqualTo(5);
        long spanDays = ChronoUnit.DAYS.between(start, LocalDate.parse(q3.end()));
        assertThat(spanDays).as("15 交易日窗口自然日跨度在 19-23").isBetween(19L, 23L);
        assertThat(q3.note()).doesNotContain("近似");
    }

    @Test
    void windowDegradesToCalendarDaysApproximationWhenTradingCalendarMissing() {
        EventCalendarQryExe exe = exe(fixedCalendar(false), fuyaoReturning(null),
                "k");
        EventCalendarQryExe.CalendarEvent q3 = exe.calendar(
                        LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31))
                .events().stream()
                .filter(e -> "ew-2026-10".equals(e.id()))
                .findFirst().orElseThrow();
        assertThat(q3.note()).as("近似模式如实标注").contains("自然日近似");
        long spanDays = ChronoUnit.DAYS.between(
                LocalDate.parse(q3.start()), LocalDate.parse(q3.end()));
        assertThat(spanDays).isEqualTo(21L);   // 15*7/5
    }

    @Test
    void benchmarkTodayThreeStates() {
        assertThat(exe(fixedCalendar(true), fuyaoReturning(null), null)
                .calendar(LocalDate.of(2026, 9, 10), LocalDate.of(2026, 9, 11))
                .benchmarkToday())
                .satisfies(b -> {
                    assertThat(b.available()).isFalse();
                    assertThat(b.note()).contains("未配置");
                });
        assertThat(exe(fixedCalendar(true), fuyaoReturning(null), "k")
                .benchmarkToday())
                .satisfies(b -> {
                    assertThat(b.available()).isFalse();
                    assertThat(b.note()).contains("竞价窗口外");
                });
        assertThat(exe(fixedCalendar(true), fuyaoReturning("{\"data\":{\"value\":1}}"),
                "k").benchmarkToday())
                .satisfies(b -> {
                    assertThat(b.available()).isTrue();
                    assertThat(b.note()).contains("value");
                });
    }

    @Test
    void findByIdResolvesRuleWindowByStableId() {
        EventCalendarQryExe exe = exe(fixedCalendar(true), fuyaoReturning(null),
                "k");
        EventRepository.EventRow row = exe.findById("ew-2026-10").orElseThrow();
        assertThat(row.kind()).isEqualTo("earnings_window");
        assertThat(row.source()).isEqualTo("rule");
        assertThat(row.endDate()).isEqualTo(LocalDate.of(2026, 10, 31));
        assertThat(exe.findById("ew-nope-99")).isEmpty();
    }
}
