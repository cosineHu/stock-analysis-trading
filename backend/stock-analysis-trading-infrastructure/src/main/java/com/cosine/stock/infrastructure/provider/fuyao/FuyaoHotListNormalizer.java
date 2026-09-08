package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.HotListRow;
import com.cosine.stock.domain.market.HotRankTrendRow;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * fuyao 热榜/飙升榜/个股排名走势（endpoints-special-data.md §5/§6/§8，票 M4-08）→
 * {@link HotListRow} / {@link HotRankTrendRow}。thscode canonical（畸形行跳过不中止
 * 整批）、null = 未披露原样保留不补零（heat/rank_change/rank_trend/rank 可空）、
 * 数值容忍 number 与数值字符串两种线格式（FuyaoLimitUpPoolNormalizer 同源）。
 */
public final class FuyaoHotListNormalizer {

    /** 热股榜/飙升榜（data = {timestamp, item[]}，item 7 字段同构）。 */
    public List<HotListRow> normalizeList(JsonNode data) {
        List<HotListRow> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        for (JsonNode q : data.path("item")) {
            String thscode = FuyaoLimitUpPoolNormalizer.canonical(q);
            if (thscode == null) {
                continue;   // 缺 thscode / 畸形代码行跳过，不中止整批
            }
            rows.add(new HotListRow(
                    thscode,
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "ticker"),
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "name"),
                    FuyaoLimitUpPoolNormalizer.intOrNull(q, "rank"),
                    FuyaoLimitUpPoolNormalizer.doubleOrNull(q, "heat"),
                    FuyaoLimitUpPoolNormalizer.intOrNull(q, "rank_change"),
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "rank_trend")));
        }
        return rows;
    }

    /**
     * 个股排名走势（data = {timestamp, item[]}，item 携 date）。date 解析失败的行
     * 跳过（快照累积表以日期为主键成分，无日期行不可累积——不臆造日期）。
     */
    public List<HotRankTrendRow> normalizeTrend(JsonNode data) {
        List<HotRankTrendRow> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        for (JsonNode q : data.path("item")) {
            String thscode = FuyaoLimitUpPoolNormalizer.canonical(q);
            LocalDate date = dateOrNull(q);
            if (thscode == null || date == null) {
                continue;
            }
            rows.add(new HotRankTrendRow(thscode, date,
                    FuyaoLimitUpPoolNormalizer.intOrNull(q, "rank")));
        }
        return rows;
    }

    /** YYYY-MM-DD（契约 date 形态）；畸形/缺失 → null（跳过该行）。 */
    private static LocalDate dateOrNull(JsonNode q) {
        String raw = FuyaoLimitUpPoolNormalizer.textOrNull(q, "date");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
