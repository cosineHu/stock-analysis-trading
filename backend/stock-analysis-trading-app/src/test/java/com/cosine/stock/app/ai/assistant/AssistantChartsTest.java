package com.cosine.stock.app.ai.assistant;

import com.cosine.stock.domain.market.MinuteKlineRow;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M56 助手工具结果附图 payload 单测：上游 custom/assistant/tools.py 的
 * _daily_kline_chart_payload / _intraday_chart_payload 逐条镜像——点数封顶、
 * 不足 2 点不附图、缺列跳过/占位语义、prev_close 键缺省，全部锁死。
 */
class AssistantChartsTest {

    private static Map<String, Object> dailyRow(String date, Double open, Double high,
                                                Double low, Double close, Double volume) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("date", date);
        row.put("open", open);
        row.put("high", high);
        row.put("low", low);
        row.put("close", close);
        row.put("volume", volume);
        return row;
    }

    @Test
    void dailyKlineEmitsKindSymbolNameAndTupledPoints() {
        Map<String, Object> chart = AssistantCharts.dailyKline("600519.SH", "贵州茅台", List.of(
                dailyRow("2026-11-17", 10.0, 11.0, 9.9, 10.5, 1234.0),
                dailyRow("2026-11-18", 10.5, 11.1, 10.2, 11.0, 1567.0),
                dailyRow("2026-11-19", 11.0, 11.5, 10.8, 11.2, 987.0)));
        assertThat(chart).isNotNull();
        assertThat(chart.get("kind")).isEqualTo("daily_kline");
        assertThat(chart.get("symbol")).isEqualTo("600519.SH");
        assertThat(chart.get("name")).isEqualTo("贵州茅台");
        @SuppressWarnings("unchecked")
        List<List<Object>> points = (List<List<Object>>) chart.get("points");
        assertThat(points).hasSize(3);
        assertThat(points.get(0)).containsExactly("2026-11-17", 10.0, 11.0, 9.9, 10.5, 1234.0);
        assertThat(points.get(2)).containsExactly("2026-11-19", 11.0, 11.5, 10.8, 11.2, 987.0);
    }

    @Test
    void dailyKlineCapsAtLast120Points() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            rows.add(dailyRow("d" + i, 1.0 + i, 2.0, 0.5, 1.5 + i, 100.0 + i));
        }
        @SuppressWarnings("unchecked")
        List<List<Object>> points = (List<List<Object>>) AssistantCharts
                .dailyKline("600519.SH", null, rows).get("points");
        assertThat(points).hasSize(120);
        assertThat(points.get(0).get(0)).isEqualTo("d30");   // 150 - 120 = 30 起截尾
        assertThat(points.get(119).get(0)).isEqualTo("d149");
    }

    @Test
    void dailyKlineSkipsRowsMissingDateOpenOrClose() {
        Map<String, Object> chart = AssistantCharts.dailyKline("600519.SH", null, List.of(
                dailyRow("2026-11-17", 10.0, 11.0, 9.9, 10.5, 1.0),
                dailyRow(null, 10.0, 11.0, 9.9, 10.5, 1.0),        // 无 date
                dailyRow("2026-11-18", null, 11.0, 9.9, 10.5, 1.0), // 无 open
                dailyRow("2026-11-19", 10.5, 11.1, 10.2, null, 1.0), // 无 close
                dailyRow("2026-11-20", 10.6, 11.2, 10.3, 11.1, 2.0)));
        assertThat(chart).isNotNull();
        @SuppressWarnings("unchecked")
        List<List<Object>> points = (List<List<Object>>) chart.get("points");
        assertThat(points).hasSize(2);   // 首尾两行存活
        assertThat(points.get(0).get(0)).isEqualTo("2026-11-17");
        assertThat(points.get(1).get(0)).isEqualTo("2026-11-20");
    }

    @Test
    void dailyKlineRoundsToThreeDecimalsAndKeepsNullVolume() {
        Map<String, Object> chart = AssistantCharts.dailyKline("600519.SH", null, List.of(
                dailyRow("2026-11-17", 10.12345, 11.0, 9.9, 10.55555, 1234.5678),
                dailyRow("2026-11-18", 10.5, 11.1, 10.2, 11.0, null)));
        @SuppressWarnings("unchecked")
        List<List<Object>> points = (List<List<Object>>) chart.get("points");
        assertThat(points.get(0).get(1)).isEqualTo(10.123);   // 四舍五入 3 位
        assertThat(points.get(0).get(4)).isEqualTo(10.556);
        assertThat(points.get(0).get(5)).isEqualTo(1234.568);
        assertThat(points.get(1).get(5)).isNull();            // 日K量缺失 null 保留（不补零）
    }

    @Test
    void dailyKlineNeedsAtLeastTwoPoints() {
        assertThat(AssistantCharts.dailyKline("600519.SH", null,
                List.of(dailyRow("2026-11-17", 10.0, 11.0, 9.9, 10.5, 1.0)))).isNull();
        assertThat(AssistantCharts.dailyKline("600519.SH", null, List.of())).isNull();
    }

    @Test
    void blankNameOmitsKey() {
        Map<String, Object> chart = AssistantCharts.dailyKline("600519.SH", "  ", List.of(
                dailyRow("2026-11-17", 10.0, 11.0, 9.9, 10.5, 1.0),
                dailyRow("2026-11-18", 10.5, 11.1, 10.2, 11.0, 2.0)));
        assertThat(chart).doesNotContainKey("name");
    }

    private static MinuteKlineRow minute(String time, double close, Double volume) {
        return new MinuteKlineRow("600519.SH", LocalDateTime.parse("2026-11-19T" + time),
                null, close, close, close, volume, null);
    }

    @Test
    void intradayEmitsHourMinutePointsAndPrevCloseBaseline() {
        Map<String, Object> chart = AssistantCharts.intraday("600519.SH", "贵州茅台", List.of(
                minute("09:31", 1443.0, 100.0),
                minute("09:32", 1444.5, 80.0),
                minute("09:33", 1442.1, null)), 1442.66);
        assertThat(chart).isNotNull();
        assertThat(chart.get("kind")).isEqualTo("intraday");
        assertThat(chart.get("symbol")).isEqualTo("600519.SH");
        assertThat(chart.get("name")).isEqualTo("贵州茅台");
        assertThat(chart.get("prev_close")).isEqualTo(1442.66);
        @SuppressWarnings("unchecked")
        List<List<Object>> points = (List<List<Object>>) chart.get("points");
        assertThat(points).hasSize(3);
        assertThat(points.get(0)).containsExactly("09:31", 1443.0, 100.0);
        // volume 缺失 → 0.0 占位（分时图量面积几何；上游同式，行情面仍 null 保留）
        assertThat(points.get(2)).containsExactly("09:33", 1442.1, 0.0);
    }

    @Test
    void intradayWithoutPrevCloseOmitsKeyAndCapsAt240() {
        List<MinuteKlineRow> rows = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            rows.add(minute(String.format("09:%02d", 30 + (i % 30)), 10.0 + i, 1.0));
        }
        Map<String, Object> chart = AssistantCharts.intraday("600519.SH", null, rows, null);
        assertThat(chart).isNotNull();
        assertThat(chart).doesNotContainKey("prev_close");
        assertThat(chart).doesNotContainKey("name");
        @SuppressWarnings("unchecked")
        List<List<Object>> points = (List<List<Object>>) chart.get("points");
        assertThat(points).hasSize(240);   // 一个交易日封顶
    }

    @Test
    void intradayNeedsAtLeastTwoPoints() {
        assertThat(AssistantCharts.intraday("600519.SH", null,
                List.of(minute("09:31", 1443.0, 1.0)), null)).isNull();
        assertThat(AssistantCharts.intraday("600519.SH", null, List.of(), null)).isNull();
    }
}
