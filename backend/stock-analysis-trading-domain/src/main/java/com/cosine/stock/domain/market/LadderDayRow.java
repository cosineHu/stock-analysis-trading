package com.cosine.stock.domain.market;

import java.util.ArrayList;
import java.util.List;

/**
 * fuyao 连板天梯单日行（endpoints-special-data.md §2，票 M3-02）。
 * 固定近 30 交易日矩阵；boards 各梯队（two_board…seven_over）每股最多 4 只。
 * seal_nextday = 次日封板情况（最近交易日为 null——无次日参考，禁止补值）。
 */
public record LadderDayRow(
        String date,
        List<LadderBoardStock> twoBoard,
        List<LadderBoardStock> threeBoard,
        List<LadderBoardStock> fourBoard,
        List<LadderBoardStock> fiveBoard,
        List<LadderBoardStock> sixBoard,
        List<LadderBoardStock> sevenOver) {

    /** 梯队内单只股票（契约 6 字段；board_num=连板天数、sign_level=标记级别）。 */
    public record LadderBoardStock(
            String thscode,
            String name,
            Integer boardNum,
            String signLevel,
            String sealNextday) {
    }

    /** 全部梯队成员拼接（梯队降序：seven_over → two_board），供按代码索引。 */
    public List<LadderBoardStock> allStocks() {
        List<LadderBoardStock> out = new ArrayList<>();
        for (List<LadderBoardStock> tier : List.of(sevenOver, sixBoard, fiveBoard,
                fourBoard, threeBoard, twoBoard)) {
            if (tier != null) {
                out.addAll(tier);
            }
        }
        return out;
    }
}
