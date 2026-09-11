package com.cosine.stock.app.event;

import java.time.Clock;
import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 个股级预约披露聚合单测（票 M8-01b）：EastmoneyClient 桩（子类覆写 appoint
 * Disclosure 返回 canned 行）——byDate 两口径（appoint/actual）/degraded/
 * 报告期候选映射/区间护栏/缓存命中不重查。
 */
class EarningsCalendarQryExeTest {

    /** canned 行：appoint=2026-07-16（已披露）/actual=2026-07-16；另一行 appoint=2026-07-17 未披露。 */
    static final class StubEastmoney extends EastmoneyClient {
        final AtomicInteger calls = new AtomicInteger();

        StubEastmoney() {
            super("http://stub");
        }

        @Override
        public List<AppointRow> appointDisclosure(String reportDate, int maxRows) {
            calls.incrementAndGet();
            if ("2026-06-30".equals(reportDate)) {
                return List.of(
                        new AppointRow("002998", "优彩资源", "002998.SZ", "2026年 半年报",
                                "2026-07-16", "2026-07-16", true, "深交所主板", "化学纤维"),
                        new AppointRow("002107", "沃华医药", "002107.SZ", "2026年 半年报",
                                "2026-07-17", null, false, "深交所主板", "医药制造"));
            }
            return List.of();   // 其他报告期无数据
        }
    }

    @Test
    void byDateUnionsAppointmentAndActualScopes() {
        EarningsCalendarQryExe exe = new EarningsCalendarQryExe(new StubEastmoney(), 600, Clock.systemUTC());
        EarningsCalendarQryExe.EarningsView view = exe.byDate(LocalDate.of(2026, 7, 16));
        assertThat(view.degraded()).isFalse();
        assertThat(view.items()).hasSize(1);
        EarningsCalendarQryExe.EarningsRow row = view.items().get(0);
        assertThat(row.symbol()).isEqualTo("002998");
        assertThat(row.isPublished()).isTrue();
        assertThat(row.appointDate()).isEqualTo("2026-07-16");
    }

    @Test
    void byDateUnpublishedRowMatchesOnAppointmentDate() {
        EarningsCalendarQryExe exe = new EarningsCalendarQryExe(new StubEastmoney(), 600, Clock.systemUTC());
        EarningsCalendarQryExe.EarningsView view = exe.byDate(LocalDate.of(2026, 7, 17));
        assertThat(view.items()).hasSize(1);
        assertThat(view.items().get(0).symbol()).isEqualTo("002107");
        assertThat(view.items().get(0).isPublished()).isFalse();
    }

    @Test
    void upstreamFailureDegradesWithNote() {
        EastmoneyClient failing = new EastmoneyClient("http://stub") {
            @Override
            public List<AppointRow> appointDisclosure(String reportDate, int maxRows) {
                return null;   // 网络/解析失败语义
            }
        };
        EarningsCalendarQryExe.EarningsView view =
                new EarningsCalendarQryExe(failing, 600, Clock.systemUTC()).byDate(LocalDate.of(2026, 7, 16));
        assertThat(view.degraded()).isTrue();
        assertThat(view.items()).isEmpty();
        assertThat(view.note()).contains("失败");
    }

    @Test
    void candidateReportDatesMapSeasons() {
        assertThat(EarningsCalendarQryExe.candidateReportDates(LocalDate.of(2026, 4, 15)))
                .containsExactly("2025-12-31", "2026-03-31");   // 年报 + Q1 并行披露季
        assertThat(EarningsCalendarQryExe.candidateReportDates(LocalDate.of(2026, 7, 16)))
                .containsExactly("2026-06-30");
        assertThat(EarningsCalendarQryExe.candidateReportDates(LocalDate.of(2026, 10, 20)))
                .containsExactly("2026-09-30");
        assertThat(EarningsCalendarQryExe.candidateReportDates(LocalDate.of(2026, 1, 20)))
                .containsExactly("2025-12-31");
    }

    @Test
    void rangeGuardrailRejectsOver31Days() {
        EarningsCalendarQryExe exe = new EarningsCalendarQryExe(new StubEastmoney(), 600, Clock.systemUTC());
        assertThatThrownBy(() -> exe.byRange(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 9, 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("31");
    }

    @Test
    void cacheHitsWithinTtl(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("probe"), "x");   // 占位避免空用例告警语义
        StubEastmoney eastmoney = new StubEastmoney();
        EarningsCalendarQryExe exe = new EarningsCalendarQryExe(eastmoney, 600, Clock.systemUTC());
        exe.byDate(LocalDate.of(2026, 7, 16));
        int callsAfterFirst = eastmoney.calls.get();
        exe.byDate(LocalDate.of(2026, 7, 16));
        assertThat(eastmoney.calls.get()).as("TTL 内命中缓存").isEqualTo(callsAfterFirst);
    }
}
