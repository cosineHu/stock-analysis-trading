package com.cosine.stock.app.event;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.TradingCalendar;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.event.EventRepository;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 事件日历聚合（票 M8-01，spec Q2）：窗口规则现算 + 手工事件自 PG + 当日盘前
 * 风向标快照。**零编造原则**：规则只覆盖确定性法定披露期（A 股财报披露截止
 * ——年报+一季报 4-30、中报 8-31、三季报 10-31）；窗口期=截止日前推
 * {@value #WINDOW_TRADING_DAYS} 个交易日（交易日历可用时精确、不可用时按自然日
 * 近似并如实标注）；FOMC 等外部日程<b>不预填</b>——经 {@code POST /api/events}
 * 手工录入（页面注「以官方公布为准」）。
 */
@Component
public class EventCalendarQryExe {

    private static final Logger log = LoggerFactory.getLogger(EventCalendarQryExe.class);

    /** 披露窗口期长度（交易日；日历不可用时按同数量自然日近似）。 */
    public static final int WINDOW_TRADING_DAYS = 15;

    private final EventRepository events;
    private final TradingCalendar calendar;
    private final FuyaoClient fuyao;
    private final FuyaoKeyResolver fuyaoKeys;

    @Autowired
    public EventCalendarQryExe(EventRepository events, TradingCalendar calendar,
                               FuyaoClient fuyao, FuyaoKeyResolver fuyaoKeys) {
        this.events = events;
        this.calendar = calendar;
        this.fuyao = fuyao;
        this.fuyaoKeys = fuyaoKeys;
    }

    /** 日历事件行（spec 冻结契约 events[] 键序）。 */
    public record CalendarEvent(String id, String kind, String title, String start,
                                String end, String scope, String source, String note) {
    }

    /** 风向标快照面（available=false 时 note 说明原因——窗口外/无 key/上游失败）。 */
    public record BenchmarkToday(boolean available, String note) {
    }

    /** 日历聚合面（契约顶层）。 */
    public record CalendarView(String start, String end, List<CalendarEvent> events,
                               BenchmarkToday benchmarkToday) {
    }

    /** 查询 [start,end] 窗口内的事件（规则现算 + manual 合并，按开始日升序）。 */
    public CalendarView calendar(LocalDate start, LocalDate end) {
        List<CalendarEvent> merged = new ArrayList<>();
        for (int year = start.getYear() - 1; year <= end.getYear() + 1; year++) {
            merged.addAll(ruleWindowsOfYear(year));
        }
        merged.addAll(events.findManualOverlapping(start, end).stream()
                .map(e -> new CalendarEvent(e.id(), e.kind(), e.title(),
                        e.startDate().toString(), e.endDate().toString(),
                        e.scope(), e.source(), e.note()))
                .toList());
        List<CalendarEvent> visible = merged.stream()
                .filter(e -> e.start().compareTo(end.toString()) <= 0
                        && e.end().compareTo(start.toString()) >= 0)
                .sorted(Comparator.comparing(CalendarEvent::start))
                .toList();
        return new CalendarView(start.toString(), end.toString(), visible, benchmarkToday());
    }

    /** 某年三个法定披露窗口（规则现算不落库；id 稳定 `ew-{year}-{month}`）。 */
    private List<CalendarEvent> ruleWindowsOfYear(int year) {
        Optional<Set<LocalDate>> tradingDays = calendar.tradingDays();
        return List.of(
                window(year, 4, 30, "年报+一季报披露窗口", "全市场",
                        "法定披露截止 4-30（年报与一季报同期）", tradingDays),
                window(year, 8, 31, "中报披露窗口", "全市场",
                        "法定披露截止 8-31", tradingDays),
                window(year, 10, 31, "三季报披露窗口", "全市场",
                        "法定披露截止 10-31", tradingDays));
    }

    /** 单窗口：截止日回推 {@value #WINDOW_TRADING_DAYS} 个交易日（日历缺→自然日近似+标注）。 */
    private CalendarEvent window(int year, int month, int day, String title, String scope,
                                 String note, Optional<Set<LocalDate>> tradingDays) {
        LocalDate deadline = LocalDate.of(year, month, day);
        String id = "ew-" + year + "-" + month;
        LocalDate windowStart;
        String noteWithMode = note;
        if (tradingDays.isPresent()) {
            LocalDate cursor = deadline;
            int left = WINDOW_TRADING_DAYS;
            while (left > 0 && cursor.isAfter(LocalDate.of(year, 1, 1))) {
                cursor = cursor.minusDays(1);
                if (tradingDays.get().contains(cursor)) {
                    left--;
                }
            }
            windowStart = cursor;
        } else {
            windowStart = deadline.minusDays(WINDOW_TRADING_DAYS * 7 / 5);   // ≈15 交易日
            noteWithMode = note + "（交易日历不可用，窗口按自然日近似）";
        }
        return new CalendarEvent(id, "earnings_window", title,
                windowStart.toString(), deadline.toString(), scope, "rule", noteWithMode);
    }

    /** 当日盘前风向标（fuyao short-term-benchmark；失败/无 key/窗口外如实 unavailable）。 */
    BenchmarkToday benchmarkToday() {
        Optional<String> key = fuyaoKeys.resolveForCurrentUser().optional();
        if (key.isEmpty()) {
            return new BenchmarkToday(false, "未配置 fuyao 密钥（用户/系统通道均无，设置中心数据源面）");
        }
        try {
            Optional<JsonNode> raw = fuyao.shortTermBenchmark(key.get());
            if (raw.isEmpty()) {
                return new BenchmarkToday(false, "风向标当日暂无数据（09:15-09:30 竞价窗口外或未生成）");
            }
            return new BenchmarkToday(true, raw.get().toString());
        } catch (RuntimeException e) {
            log.info("event benchmark unavailable: {}", SafeEcho.sanitize(e.toString()));
            return new BenchmarkToday(false, "风向标取数失败（上游不可达或限流）");
        }
    }

    /** 详情视图（架构巡检 C3 治理：web 层不再感知 event 仓储行类型）。 */
    public record EventView(String id, String kind, String title, String start, String end,
                            String scope, String source, String note) {
    }

    /** 分析面视图（verdict/provenance 原始 jsonb 串，web 层 rawJson 直透）。 */
    public record AnalysisJson(String verdictJson, String provenanceJson) {
    }

    /** 详情：日历事件视图（rule 现算 + manual 同形）。 */
    public Optional<EventView> detail(String id) {
        return findById(id).map(EventCalendarQryExe::toView);
    }

    /** 详情分析面（event_analyses jsonb 原串；无分析 → empty）。 */
    public Optional<AnalysisJson> analysisOf(String id) {
        return events.findAnalysis(id)
                .map(r -> new AnalysisJson(r.verdictJson(), r.provenanceJson()));
    }

    static EventView toView(EventRepository.EventRow row) {
        return new EventView(row.id(), row.kind(), row.title(), row.startDate().toString(),
                row.endDate().toString(), row.scope(), row.source(), row.note());
    }

    /** 事件详情（rule 窗口按 id 现算匹配；manual 自 PG）。 */
    public Optional<EventRepository.EventRow> findById(String id) {
        Optional<EventRepository.EventRow> manual = events.findById(id);
        if (manual.isPresent()) {
            return manual;
        }
        // M60（M52 同款口径）：年切换时刻北京时间口径（UTC 容器差 8h）
        int thisYear = MarketSessions.cnToday().getYear();
        List<CalendarEvent> rules = new ArrayList<>(ruleWindowsOfYear(thisYear));
        rules.addAll(ruleWindowsOfYear(thisYear + 1));
        rules.addAll(ruleWindowsOfYear(thisYear - 1));
        return rules.stream()
                .filter(e -> e.id().equals(id))
                .findFirst()
                .map(e -> new EventRepository.EventRow(e.id(), e.kind(), e.title(),
                        LocalDate.parse(e.start()), LocalDate.parse(e.end()),
                        e.scope(), e.source(), e.note(), null, Instant.now()));
    }
}
