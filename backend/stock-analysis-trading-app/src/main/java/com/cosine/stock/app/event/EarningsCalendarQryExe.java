package com.cosine.stock.app.event;

import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 个股级预约披露查询（票 M8-01b，spec Q2 供给路径④）：东财 datacenter
 * {@code RPT_PUBLIC_BS_APPOIN}（AKShare 预约披露同源，实测接通 2026-09-10）。
 *
 * <p>两口径：byDate=某日预约/实际披露清单（appoint==date 未披露 ∪ actual==date
 * 已披露，is_published 区分）；byRange=逐日聚合（护栏 31 天防全表拉取——上游按
 * 报告期分页 1851 页量级，逐日过滤在本客户端分页内完成）。日级 TTL 缓存
 * （预约披露数据源逐日 EITIME 更新）。失败/超时 → degraded 空清单 + note（M7 模式）。
 */
@Component
public class EarningsCalendarQryExe {

    private static final Logger log = LoggerFactory.getLogger(EarningsCalendarQryExe.class);

    /** 单日查询护栏（byRange 逐日聚合上限）。 */
    public static final int MAX_RANGE_DAYS = 31;
    /** 单报告期最大行数护栏（上游全表 1851 页量级）。 */
    public static final int MAX_ROWS_PER_REPORT = 20_000;

    private final EastmoneyClient eastmoney;
    private final long cacheTtlMillis;
    private final Map<String, CacheLine> cache = new LinkedHashMap<>();
    private static final DateTimeFormatter REPORT_DATE = DateTimeFormatter.ISO_LOCAL_DATE;

    public EarningsCalendarQryExe(EastmoneyClient eastmoney,
                                  @Value("${app.event.earnings-cache-ttl-seconds:21600}") long cacheTtlSeconds) {
        this.eastmoney = eastmoney;
        this.cacheTtlMillis = cacheTtlSeconds * 1000L;
    }

    /** 单行视图（契约 items[] 键序；snake 经控制器 Map 手拼或 record 直出）。 */
    public record EarningsRow(String symbol, String name, String secucode,
                              @JsonProperty("report_name") String reportName,
                              @JsonProperty("appoint_date") String appointDate,
                              @JsonProperty("actual_date") String actualDate,
                              @JsonProperty("is_published") boolean isPublished,
                              String market, String board) {
    }

    /** 查询面（契约顶层）。 */
    public record EarningsView(String date, boolean degraded, String note, List<EarningsRow> items) {
    }

    /** 某日预约/实际披露清单。 */
    public EarningsView byDate(LocalDate date) {
        String key = date.toString();
        CacheLine line = cache.get(key);
        if (line != null && System.currentTimeMillis() - line.builtAt < cacheTtlMillis) {
            return line.view;
        }
        EarningsView view = build(date);
        if (cache.size() > 64) {
            cache.clear();   // 简单防膨胀（日级键量级小）
        }
        cache.put(key, new CacheLine(view, System.currentTimeMillis()));
        return view;
    }

    /** 区间逐日聚合（护栏 {@value #MAX_RANGE_DAYS} 天）。 */
    public List<EarningsView> byRange(LocalDate start, LocalDate end) {
        if (end.isBefore(start)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }
        if (start.plusDays(MAX_RANGE_DAYS).isBefore(end)) {
            throw new IllegalArgumentException(
                    "区间最长 " + MAX_RANGE_DAYS + " 天（防全表拉取，请缩小区间）");
        }
        List<EarningsView> views = new ArrayList<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            views.add(byDate(d));
        }
        return views;
    }

    private EarningsView build(LocalDate date) {
        // 报告期推断：预约披露按报告期组织——Q1=03-31/中报=06-30/Q3=09-30/年报=12-31 中
        // 距离查询日「已截止最久」的报告期即当期披露季。简化：查询日落在哪一季的披露
        // 窗口（4 月→Q1+年报、7-8 月→中报、10 月→Q3、1-4 月上年年报），多报告期并行查。
        List<String> reportDates = candidateReportDates(date);
        List<EarningsRow> rows = new ArrayList<>();
        for (String reportDate : reportDates) {
            List<EastmoneyClient.AppointRow> raw = eastmoney.appointDisclosure(reportDate, MAX_ROWS_PER_REPORT);
            if (raw == null) {
                log.info("earnings calendar degraded: report={} upstream failed", reportDate);
                return new EarningsView(date.toString(), true,
                        "东财预约披露取数失败（上游不可达）——可稍后重试", List.of());
            }
            for (EastmoneyClient.AppointRow row : raw) {
                boolean byAppoint = date.toString().equals(row.appointDate());
                boolean byActual = Boolean.TRUE.equals(row.isPublished())
                        && date.toString().equals(row.actualDate());
                if (byAppoint || byActual) {
                    rows.add(new EarningsRow(row.symbol(), row.name(), row.secucode(),
                            row.reportName(), row.appointDate(), row.actualDate(),
                            row.isPublished(), row.market(), row.board()));
                }
            }
        }
        rows.sort(java.util.Comparator.comparing(EarningsRow::symbol,
                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
        return new EarningsView(date.toString(), false, null, List.copyOf(rows));
    }

    /**
     * 查询日当季的候选报告期（披露季映射：4 月→年报(上年末)+Q1、
     * 5-8 月→中报、9-10 月→Q3、11-12+1-3 月→年报）。多候选并查（并集去重由
     * actual/appoint 口径天然保证——不同报告期行不重叠）。
     */
    static List<String> candidateReportDates(LocalDate date) {
        int y = date.getYear();
        int m = date.getMonthValue();
        List<String> out = new ArrayList<>();
        switch (m) {
            case 4 -> {
                out.add(LocalDate.of(y - 1, 12, 31).toString());   // 年报
                out.add(LocalDate.of(y, 3, 31).toString());        // Q1
            }
            case 5, 6, 7, 8 -> out.add(LocalDate.of(y, 6, 30).toString());
            case 9, 10 -> out.add(LocalDate.of(y, 9, 30).toString());
            default -> out.add(LocalDate.of(m >= 11 ? y : y - 1, 12, 31).toString());
        }
        return out;
    }

    private record CacheLine(EarningsView view, long builtAt) {
    }
}
