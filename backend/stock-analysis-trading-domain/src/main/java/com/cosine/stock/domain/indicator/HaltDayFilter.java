package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;

import java.util.ArrayList;
import java.util.List;

/**
 * 停牌日过滤（票 M2-02；TSP pipeline.filter_halt_days 读取侧镜像）。
 *
 * <p>停牌判据：open=high=0（无集合竞价；close 可能被数据源填为昨收，不能要求全零），
 * 或 volume=amount=0（旧版实时落盘兼容判据）。停牌行会在指标计算前剔除，
 * 否则零成交/填昨收的价格污染 MA/量比等窗口。
 * volume/amount 为 null = 未披露 ≠ 0（ADR null 语义），不判停牌。
 */
public final class HaltDayFilter {

    private HaltDayFilter() {
    }

    /** 该行是否停牌（须从指标输入中剔除）。 */
    public static boolean isHalted(KlineRow row) {
        boolean openHighZero = row.open() == 0 && row.high() == 0;
        boolean zeroTurnover = row.volume() != null && row.volume() == 0
                && row.amount() != null && row.amount() == 0;
        return openHighZero || zeroTurnover;
    }

    /** 剔除停牌行（保持原顺序）。 */
    public static List<KlineRow> filter(List<KlineRow> rows) {
        List<KlineRow> out = new ArrayList<>(rows.size());
        for (KlineRow row : rows) {
            if (!isHalted(row)) {
                out.add(row);
            }
        }
        return out;
    }
}
