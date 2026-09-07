package com.cosine.stock.domain.indicator;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 趋势/基础族指标计算器（票 M2-02，纯 domain 无 Spring）。
 *
 * <p>口径逐列镜像 TSP pipeline.compute_indicators
 * （external/tick-stock-panel/backend/app/indicators/pipeline.py，baseline e9359c4fa77e）：
 * <pre>
 * maN        = rolling_mean(adjusted close, N)          行数 &lt; N → null
 * vol_ma5    = rolling_mean(volume, 5)（含当日）         不足 5 或窗口含未披露(null) → null
 * vol_ratio_5d = volume / mean(volume.shift(1).rolling_mean(5))
 *              = 今日量 / 前 5 日均量（不含当日）        前置 &lt; 5 → null；分母 0 → inf → null
 * change_pct = adjusted_close / prev_adjusted_close − 1  首行 → null；昨收 0 → null
 * （全部浮点列落盘前 NaN/Inf → null，镜像 compute_all 清洗）
 * </pre>
 *
 * <p>复权边界（spec Implementation Decisions）：指标在<b>前复权价</b>上计算
 * （{@link ForwardAdjustmentCalculator}，M1 票14 复用），停牌行先经
 * {@link HaltDayFilter} 剔除（TSP filter_halt_days 同语义）。
 *
 * <p>增量语义：{@link #newState()} 建态后逐行 {@link #append}——与
 * {@link #compute(List)} 全量折叠共享同一窗口算术，逐位相等
 * （{@code TrendBasicIndicatorIncrementalTest} 不变量锁定）。
 */
public final class TrendBasicIndicatorCalculator {

    private TrendBasicIndicatorCalculator() {
    }

    /** 全量重算（单 symbol，行序即推进序；调用方保证按 date 升序、已停牌过滤）。 */
    public static List<TrendBasicIndicators> compute(List<KlineRow> adjustedRows) {
        List<TrendBasicIndicators> out = new ArrayList<>(adjustedRows.size());
        TrendBasicIndicatorState state = newState();
        for (KlineRow row : adjustedRows) {
            out.add(append(state, row));
        }
        return out;
    }

    /**
     * 便捷全量：原始（未复权）行情 + 复权因子 → 停牌过滤 → 前复权 → 逐 symbol 计算。
     * 行序在 symbol 内按 date 升序重排（与 TSP sort(["symbol","date"]) 等价）；
     * 输出按 symbol 首次出现顺序分组拼接。
     */
    public static List<TrendBasicIndicators> compute(List<KlineRow> rawRows,
                                                     List<AdjustmentFactor> factors) {
        if (rawRows.isEmpty()) {
            return List.of();
        }
        Map<String, List<KlineRow>> bySymbol = new LinkedHashMap<>();
        for (KlineRow row : HaltDayFilter.filter(rawRows)) {
            bySymbol.computeIfAbsent(row.symbol(), s -> new ArrayList<>()).add(row);
        }
        List<KlineRow> adjusted = ForwardAdjustmentCalculator.forwardAdjust(
                bySymbol.values().stream().flatMap(List::stream).toList(), factors);

        List<TrendBasicIndicators> out = new ArrayList<>(adjusted.size());
        List<KlineRow> current = new ArrayList<>();
        String currentSymbol = adjusted.get(0).symbol();
        for (KlineRow row : adjusted) {
            if (!row.symbol().equals(currentSymbol)) {
                out.addAll(computeSorted(current));
                current = new ArrayList<>();
                currentSymbol = row.symbol();
            }
            current.add(row);
        }
        out.addAll(computeSorted(current));
        return out;
    }

    private static List<TrendBasicIndicators> computeSorted(List<KlineRow> rows) {
        rows.sort(Comparator.comparing(KlineRow::date));
        return compute(rows);
    }

    /** 新建（冷启动）增量状态。 */
    public static TrendBasicIndicatorState newState() {
        return new TrendBasicIndicatorState();
    }

    /** 追加一行（前复权、已停牌过滤；单 symbol 按 date 升序）并产出该行指标列。 */
    public static TrendBasicIndicators append(TrendBasicIndicatorState state, KlineRow adjustedRow) {
        // vol_ratio 分母 = 前 5 日均量（不含当日）——先取分母再 push 今日量
        Double volRatio5d = null;
        Double prevVolMean = state.meanVolumeBeforePush(TrendBasicIndicatorState.VOL_WINDOW);
        if (adjustedRow.volume() != null && prevVolMean != null) {
            volRatio5d = clean(adjustedRow.volume() / prevVolMean);
        }

        // change_pct 在 push 前用旧 prevClose（首行 null）
        Double changePct = null;
        Double prevClose = state.prevClose();
        if (prevClose != null && prevClose != 0) {
            changePct = clean(adjustedRow.close() / prevClose - 1);
        }

        state.push(adjustedRow.close(), adjustedRow.volume());

        return new TrendBasicIndicators(
                state.meanClose(5),
                state.meanClose(10),
                state.meanClose(20),
                state.meanClose(30),
                state.meanClose(60),
                state.meanVolume(TrendBasicIndicatorState.VOL_WINDOW),
                volRatio5d,
                changePct);
    }

    /** NaN/Inf → null（TSP compute_all 落盘前清洗镜像；有限值原样返回）。 */
    static Double clean(double value) {
        return Double.isFinite(value) ? value : null;
    }
}
