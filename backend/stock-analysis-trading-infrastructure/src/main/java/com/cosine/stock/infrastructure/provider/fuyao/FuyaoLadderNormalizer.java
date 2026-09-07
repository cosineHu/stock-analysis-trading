package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.LadderDayRow;
import com.cosine.stock.domain.market.LadderDayRow.LadderBoardStock;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * fuyao 连板天梯（endpoints-special-data.md §2）→ {@link LadderDayRow}
 * （票 M3-02）。boards 六梯队（two_board…seven_over）缺梯队 = 空列表（正常行为）；
 * seal_nextday 最近交易日为 null 原样保留。归一口径同涨停池 normalizer。
 */
public final class FuyaoLadderNormalizer {

    public List<LadderDayRow> normalize(JsonNode data) {
        List<LadderDayRow> rows = new ArrayList<>();
        if (data == null || !data.isObject()) {
            return rows;
        }
        for (JsonNode day : data.path("item")) {
            String date = day.path("date").asText(null);
            if (date == null || date.isBlank()) {
                continue;   // 缺日期行跳过（无归属即无意义），不中止整批
            }
            JsonNode boards = day.path("boards");
            rows.add(new LadderDayRow(
                    date,
                    tier(boards, "two_board"),
                    tier(boards, "three_board"),
                    tier(boards, "four_board"),
                    tier(boards, "five_board"),
                    tier(boards, "six_board"),
                    tier(boards, "seven_over")));
        }
        return rows;
    }

    private static List<LadderBoardStock> tier(JsonNode boards, String field) {
        List<LadderBoardStock> out = new ArrayList<>();
        JsonNode arr = boards.path(field);
        if (!arr.isArray()) {
            return out;     // 缺梯队 = 空（契约正常行为，不是数据错误）
        }
        for (JsonNode q : arr) {
            String thscode = FuyaoLimitUpPoolNormalizer.canonical(q);
            if (thscode == null) {
                continue;
            }
            out.add(new LadderBoardStock(
                    thscode,
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "name"),
                    FuyaoLimitUpPoolNormalizer.intOrNull(q, "board_num"),
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "sign_level"),
                    FuyaoLimitUpPoolNormalizer.textOrNull(q, "seal_nextday")));
        }
        return out;
    }
}
