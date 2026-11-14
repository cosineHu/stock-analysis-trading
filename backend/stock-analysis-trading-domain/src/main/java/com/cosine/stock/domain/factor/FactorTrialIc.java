package com.cosine.stock.domain.factor;

import com.cosine.stock.domain.backtest.NumericCompat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 因子试算 Rank IC 摘要（票 M4-05，api/factors.py trial 公式的 domain 纯函数化）。
 *
 * <p>口径逐条镜像 TSP trial：次日报 = close.shift(-1)/close − 1（symbol 段内）；
 * 因子 null 行剔出后计 null_ratio（分母 = 面板总行数）；逐交易日截面
 * Spearman IC = corr(rank(因子), rank(次日报))（平均秩、双零方差 → null 剔除）；
 * 取尾部 maxDates 日；统计 = mean / std(ddof=0) / ir = mean/std / 胜率 (ic&gt;0)。
 * 数值舍入走 {@link com.cosine.stock.domain.backtest.NumericCompat#pyRound}
 * （Python round-half-even，对拍纪律）。
 */
public final class FactorTrialIc {

    private FactorTrialIc() {
    }

    /** 单日 IC 点（ic 为<b>未舍入</b>原始值——统计走原始值（TSP 未舍入列口径），
     * 仅 {@link TrialIcResult#toPayload()} 展示层舍入）。 */
    public record IcPoint(LocalDate date, double ic, int nSymbols) {
    }

    /**
     * IC 摘要（icMean/icStd/ir/icWinRate 可为 null = 样本不足，如实不给）。
     *
     * @param ok        恒 true（trial 编译已过；全空输出也是 ok + message）
     * @param nDates    有效 IC 日数
     * @param nullRatio 因子 null 行占比（面板总行数分母；4 位舍入）
     * @param icMean    IC 均值（4 位舍入）
     * @param icStd     IC 标准差 ddof=0（4 位舍入）
     * @param ir        IR = mean/std（3 位舍入；std null/0 → null）
     * @param icWinRate IC &gt; 0 占比（4 位舍入）
     * @param series    日 IC 序列（升序，尾部 maxDates 日）
     * @param message   全空/无有效截面时的提示（正常为 null）
     */
    public record TrialIcResult(boolean ok, int nDates, Double nullRatio, Double icMean,
                                Double icStd, Double ir, Double icWinRate, Double tNeweyWest,
                                List<IcPoint> series, String message) {

        /** trial 响应形状（FactorTrialResponse 键对齐）。 */
        public Map<String, Object> toPayload() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", ok);
            body.put("n_dates", nDates);
            body.put("null_ratio", nullRatio);
            body.put("ic_mean", icMean);
            body.put("ic_std", icStd);
            body.put("ir", ir);
            body.put("ic_win_rate", icWinRate);
            body.put("t_newey_west", tNeweyWest);   // metrics_v2（NW HAC lag=1，票 M4-07 接线）
            List<Map<String, Object>> points = new ArrayList<>();
            for (IcPoint p : series) {
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("date", p.date().toString());
                point.put("ic", round(p.ic(), 4));   // TSP ic_series 展示层 round(ic,4)
                point.put("n_symbols", p.nSymbols());
                points.add(point);
            }
            body.put("ic_series", points);
            if (message != null) {
                body.put("message", message);
            }
            return body;
        }
    }

    /**
     * 计算试算 IC。
     *
     * @param matrix        面板（需含 close 列；(symbol,date) 升序）
     * @param factorValues  因子值（面板全长；NaN = null）
     * @param maxDates      取尾部最大交易日数
     */
    public static TrialIcResult compute(FactorMatrix matrix, double[] factorValues, int maxDates) {
        int totalRows = matrix.rowCount();
        double[] close = matrix.columnRaw("close");

        // 次日报（段内 shift(-1)；末日/NaN → NaN）
        double[] nextReturn = new double[totalRows];
        Arrays.fill(nextReturn, Double.NaN);
        for (int s = 0; s < matrix.segmentCount(); s++) {
            int start = matrix.segmentStart(s);
            int end = matrix.segmentEnd(s);
            for (int t = start; t < end - 1; t++) {
                if (!Double.isNaN(close[t]) && !Double.isNaN(close[t + 1]) && close[t] != 0) {
                    nextReturn[t] = close[t + 1] / close[t] - 1;
                }
            }
        }

        // 因子非空行（TSP filter(FACTOR_COLUMN.is_not_null)）
        List<Integer> validRows = new ArrayList<>();
        for (int i = 0; i < totalRows; i++) {
            if (!Double.isNaN(factorValues[i])) {
                validRows.add(i);
            }
        }
        if (validRows.isEmpty()) {
            return new TrialIcResult(true, 0, 1.0, null, null, null, null, null,
                    List.of(), "试算区间内公式输出全为空 (检查预热窗口与数据范围)");
        }
        double nullRatio = round(1.0 - validRows.size() / (double) Math.max(totalRows, 1), 4);

        // 逐交易日截面 Spearman IC（因子/次报均非空的行；≥2 标的）
        TreeMap<LocalDate, List<Integer>> byDate = new TreeMap<>();
        for (int row : validRows) {
            if (!Double.isNaN(nextReturn[row])) {
                byDate.computeIfAbsent(matrix.date(row), d -> new ArrayList<>()).add(row);
            }
        }
        List<IcPoint> points = new ArrayList<>();
        for (Map.Entry<LocalDate, List<Integer>> e : byDate.entrySet()) {
            List<Integer> rows = e.getValue();
            if (rows.size() < 2) {
                continue;
            }
            double[] f = new double[rows.size()];
            double[] r = new double[rows.size()];
            for (int i = 0; i < rows.size(); i++) {
                f[i] = factorValues[rows.get(i)];
                r[i] = nextReturn[rows.get(i)];
            }
            double ic = pearson(averageRanks(f), averageRanks(r));
            // 非有限剔除（上游 pl.col("ic").is_not_null() & is_finite() 对偶）：
            // 零方差截面 pearson 产 NaN，防御性扩到 ±Infinity
            if (!Double.isFinite(ic)) {
                continue;
            }
            points.add(new IcPoint(e.getKey(), ic, rows.size()));   // 原始值入列，展示层才舍入
        }
        if (points.isEmpty()) {
            return new TrialIcResult(true, 0, nullRatio, null, null, null, null, null,
                    List.of(), "无有效 IC 截面 (需每期 ≥2 只标的)");
        }
        List<IcPoint> tail = points.size() > maxDates
                ? points.subList(points.size() - maxDates, points.size()) : points;

        double[] ics = new double[tail.size()];
        int wins = 0;
        for (int i = 0; i < tail.size(); i++) {
            ics[i] = tail.get(i).ic();
            if (ics[i] > 0) {
                wins++;
            }
        }
        double mean = meanOf(ics);
        // ddof=0：单元素序列 std = 0.0（TSP polars 同口径），ir 因除零为 null
        Double std = tail.size() > 1 ? stdOf(ics) : 0.0;
        Double ir = std == null || std == 0 ? null : mean / std;
        // Newey-West t (lag=1)：与检验页同源口径；样本 <5 不给（api/factors.py trial 同门禁）
        Double tNeweyWest = tail.size() >= 5 ? neweyWestT(ics) : null;
        return new TrialIcResult(true, tail.size(), nullRatio,
                round(mean, 4), std == null ? null : round(std, 4),
                ir == null ? null : round(ir, 3), round(wins / (double) tail.size(), 4),
                tNeweyWest, List.copyOf(tail), null);
    }

    /** NW HAC t（lag=1，日频 1 日前瞻）；样本不足/方差退化 → null（展示层 3 位舍入）。 */
    private static Double neweyWestT(double[] ics) {
        FactorStatsV2.NewyWest nw = FactorStatsV2.neweyWestT(ics, 1);
        return nw == null ? null : round(nw.tStat(), 3);
    }

    /** 平均秩（并列取平均；NaN 参与排序前剔除——调用方已保证无 NaN）。 */
    static double[] averageRanks(double[] values) {
        int n = values.length;
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Double.compare(values[a], values[b]));
        double[] ranks = new double[n];
        int i = 0;
        while (i < n) {
            int j = i;
            while (j + 1 < n && values[order[j + 1]] == values[order[i]]) {
                j++;
            }
            double avg = (i + j) / 2.0 + 1;
            for (int k = i; k <= j; k++) {
                ranks[order[k]] = avg;
            }
            i = j + 1;
        }
        return ranks;
    }

    /** Pearson 相关（零方差 → NaN，调用方剔除）。 */
    static double pearson(double[] a, double[] b) {
        int n = a.length;
        double ma = meanOf(a);
        double mb = meanOf(b);
        double cov = 0;
        double va = 0;
        double vb = 0;
        for (int i = 0; i < n; i++) {
            double da = a[i] - ma;
            double db = b[i] - mb;
            cov += da * db;
            va += da * da;
            vb += db * db;
        }
        double den = Math.sqrt(va) * Math.sqrt(vb);
        return den == 0 ? Double.NaN : cov / den;
    }

    private static double meanOf(double[] values) {
        double sum = 0;
        for (double v : values) {
            sum += v;
        }
        return sum / values.length;
    }

    private static double stdOf(double[] values) {
        double mean = meanOf(values);
        double sse = 0;
        for (double v : values) {
            sse += (v - mean) * (v - mean);
        }
        return Math.sqrt(sse / values.length);   // ddof=0（TSP trial std 口径）
    }

    private static double round(double value, int digits) {
        return NumericCompat.pyRound(value, digits);
    }
}
