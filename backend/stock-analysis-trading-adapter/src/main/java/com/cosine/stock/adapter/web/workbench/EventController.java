package com.cosine.stock.adapter.web.workbench;

import com.cosine.stock.client.exception.EventErrors;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.event.EventAdminCmdExe;
import com.cosine.stock.app.event.EarningsCalendarQryExe;
import com.cosine.stock.app.event.EventAnalysisExe;
import com.cosine.stock.app.event.EventCalendarQryExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.event.EventRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 事件日历端点（票 M8-01，spec 冻结契约）：GET /api/events/calendar（窗口规则
 * 现算 + manual 合并 + 风向标快照）/ POST /api/events（ADMIN 手工录入——外部
 * 日程零编造由用户录入）/ GET /api/events/{id}（详情 + analysis 若有）。
 * EVT-001 参数/EVT-403 非 ADMIN（均走缺省 400 面——注册表免登记）。
 */
@RestController
@RequestMapping("/api/events")
public class EventController {

    private final EventCalendarQryExe calendar;
    private final EventAdminCmdExe admin;
    private final EarningsCalendarQryExe earnings;
    private final EventAnalysisExe analysis;
    private final EventRepository repository;
    private final UserContextResolver users;

    public EventController(EventCalendarQryExe calendar, EventAdminCmdExe admin,
                           EarningsCalendarQryExe earnings, EventAnalysisExe analysis,
                           EventRepository repository, UserContextResolver users) {
        this.calendar = calendar;
        this.admin = admin;
        this.earnings = earnings;
        this.analysis = analysis;
        this.repository = repository;
        this.users = users;
    }

    /** 日历：?start=&end=（缺省今日→+90 天；倒序容错自动交换）。 */
    @GetMapping("/calendar")
    public Map<String, Object> calendar(@RequestParam(required = false) String start,
                                        @RequestParam(required = false) String end) {
        LocalDate startDate = EventAdminCmdExe.parseDate(start);
        LocalDate endDate = EventAdminCmdExe.parseDate(end);
        LocalDate today = LocalDate.now();
        if (startDate == null) {
            startDate = today;
        }
        if (endDate == null) {
            endDate = today.plusDays(90);
        }
        if (endDate.isBefore(startDate)) {
            LocalDate tmp = startDate;
            startDate = endDate;
            endDate = tmp;
        }
        EventCalendarQryExe.CalendarView view = calendar.calendar(startDate, endDate);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("window", Map.of("start", view.start(), "end", view.end()));
        resp.put("events", view.events());
        resp.put("benchmark_today", Map.of(
                "available", view.benchmarkToday().available(),
                "note", view.benchmarkToday().note()));
        return resp;
    }

    /** 手工录入（ADMIN）：{title, date, scope?, note?} → {id}。 */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        String title = str(body.get("title"));
        LocalDate date = EventAdminCmdExe.parseDate(str(body.get("date")));
        if (date == null) {
            throw EventErrors.schemaInvalid("date 必须为 yyyy-MM-dd");
        }
        EventAdminCmdExe.Created created =
                admin.createManual(title, date, str(body.get("scope")), str(body.get("note")));
        return Map.of("id", created.id());
    }

    /** 事件详情：{event:{...}, analysis:{verdict, provenance, reused?}|null}。 */
    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        users.currentUserId();   // 登录门（全局链已拦，此处显式语义化）
        EventRepository.EventRow row = calendar.findById(id)
                .orElseThrow(() -> EventErrors.eventNotFound(id));
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", row.id());
        event.put("kind", row.kind());
        event.put("title", row.title());
        event.put("start", row.startDate().toString());
        event.put("end", row.endDate().toString());
        event.put("scope", row.scope());
        event.put("source", row.source());
        event.put("note", row.note());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("event", event);
        EventRepository.AnalysisRow analysis = repository.findAnalysis(id).orElse(null);
        if (analysis != null) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("verdict", rawJson(analysis.verdictJson()));
            a.put("provenance", rawJson(analysis.provenanceJson()));
            resp.put("analysis", a);
        } else {
            resp.put("analysis", null);
        }
        return resp;
    }

    /** 事件影响 AI 分析（幂等复用；LLM 未配置 fail-closed 400）。 */
    @PostMapping("/{id}/analyze")
    public Map<String, Object> analyze(@PathVariable String id) {
        users.currentUserId();
        EventAnalysisExe.AnalysisDone done = analysis.analyze(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("reused", done.reused());
        if (done.row() != null) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("verdict", rawJson(done.row().verdictJson()));
            a.put("provenance", rawJson(done.row().provenanceJson()));
            resp.put("analysis", a);
        }
        resp.put("verdict_degraded", done.verdictDegraded());
        return resp;
    }

    /** 个股级预约披露：?date=（单日）或 ?start=&end=（区间≤31 天）。 */
    @GetMapping("/earnings")
    public Object earnings(@RequestParam(required = false) String date,
                           @RequestParam(required = false) String start,
                           @RequestParam(required = false) String end) {
        users.currentUserId();
        LocalDate d = EventAdminCmdExe.parseDate(date);
        if (d != null) {
            return earningsPayload(earnings.byDate(d));
        }
        LocalDate startDate = EventAdminCmdExe.parseDate(start);
        LocalDate endDate = EventAdminCmdExe.parseDate(end);
        if (startDate == null || endDate == null) {
            throw new BizException("EVT-001", "须提供 date 或 start+end（yyyy-MM-dd）");
        }
        List<Object> views = new java.util.ArrayList<>();
        for (EarningsCalendarQryExe.EarningsView view : earnings.byRange(startDate, endDate)) {
            views.add(earningsPayload(view));
        }
        return views;
    }

    private static Map<String, Object> earningsPayload(EarningsCalendarQryExe.EarningsView view) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("date", view.date());
        resp.put("degraded", view.degraded());
        resp.put("note", view.note());
        resp.put("items", view.items());
        return resp;
    }

    /** JSON 文本→Jackson2 树再转 Object（Jackson3 直序列化 JsonNode 元数据垃圾坑，M5/M7 同款）。 */
    private static Object rawJson(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }
}
