package com.cosine.stock.app.ai.assistant;

import com.cosine.stock.domain.market.MinuteKlineRow;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M56 助手工具结果附图 payload（上游 custom/assistant/tools.py 的
 * {@code _daily_kline_chart_payload} / {@code _intraday_chart_payload} 逐条镜像）：
 * {@code tool_result.charts} 数组项，vendor 前端 DailyChartCard 自动渲染
 * （日K蜡烛 / 当日分时折线）——m10b deviations 五「不回传 charts」的后续增强。
 * 纯函数（无图表依赖）：不足 2 点或全部行缺列 → null 不附图（上游同语义，
 * 不阻断行情回答）。
 */
public final class AssistantCharts {

    /** 日K点数封顶（上游同值：避免长区间把 NDJSON 流式事件撑大）。 */
    private static final int DAILY_MAX_POINTS = 120;
    /** 分时点数封顶（一个交易日 240 分钟，上游同值）。 */
    private static final int INTRADAY_MAX_POINTS = 240;

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private AssistantCharts() {
    }

    /**
     * 日K小图：points [date, open, high, low, close, volume]。date/open/close
     * 任一缺失的行跳过；volume 缺失 null 保留（上游 _num 同式，日K量列不补零）。
     * 输入即 {@code get_stock_daily} 已投影的行 Map（date 已字符串化）。
     */
    public static Map<String, Object> dailyKline(String symbol, String name,
                                                 List<Map<String, Object>> rows) {
        List<Object[]> points = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object date = row.get("date");
            Double open = num(row.get("open"));
            Double close = num(row.get("close"));
            if (date == null || open == null || close == null) {
                continue;
            }
            points.add(new Object[]{String.valueOf(date), open, num(row.get("high")),
                    num(row.get("low")), close, num(row.get("volume"))});
        }
        if (points.size() < 2) {
            return null;
        }
        int from = Math.max(0, points.size() - DAILY_MAX_POINTS);
        List<List<Object>> tail = new ArrayList<>();
        for (int i = from; i < points.size(); i++) {
            tail.add(Arrays.asList(points.get(i)));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "daily_kline");
        payload.put("symbol", symbol);
        if (name != null && !name.isBlank()) {
            payload.put("name", name);
        }
        payload.put("points", tail);
        return payload;
    }

    /**
     * 当日分时小图：points [HH:mm, close, volume]。volume 缺失以 0.0 占位——
     * 上游同式：分时量是折线下方面积渲染，null 会破坏归一化缩放；分钟行情数据面
     * （minute-range 端点）仍 null 保留，此处仅图元几何。prev_close = 昨收基准线
     * （快照行携带），null 不附键（vendor 按缺省不画基准线）。
     */
    public static Map<String, Object> intraday(String symbol, String name,
                                               List<MinuteKlineRow> rows, Double prevClose) {
        if (rows == null || rows.size() < 2) {
            return null;
        }
        List<List<Object>> points = new ArrayList<>(rows.size());
        for (MinuteKlineRow row : rows) {
            Double volume = row.volume();
            points.add(Arrays.asList(row.datetime().toLocalTime().format(HH_MM),
                    round3(row.close()), volume == null ? 0.0 : round2(volume)));
        }
        int from = Math.max(0, points.size() - INTRADAY_MAX_POINTS);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "intraday");
        payload.put("symbol", symbol);
        if (name != null && !name.isBlank()) {
            payload.put("name", name);
        }
        payload.put("points", points.subList(from, points.size()));
        if (prevClose != null) {
            payload.put("prev_close", prevClose);
        }
        return payload;
    }

    /** 上游 _num 同式：非有限（null/NaN/inf）→ null；有限四舍五入 3 位。 */
    private static Double num(Object v) {
        double d = v instanceof Number n ? n.doubleValue() : Double.NaN;
        return Double.isFinite(d) ? round3(d) : null;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
