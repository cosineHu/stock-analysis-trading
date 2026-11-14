package com.cosine.stock.domain.indicator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 关键价位计算（上游 {@code app/indicators/levels.py} 的逐段移植）：输入升序
 * enriched 日K（前复权 OHLC + 换手率 + 成交量），输出 11 组结构化价位点 +
 * 带状指标逐日序列。纯函数、无 IO；NaN/空值全过滤，缺数据返空组不抛异常。
 *
 * <p>与上游的<b>数据面偏差</b>（诚实声明）：上游日K存储自带预计算指标列
 * （ma20/ma60/atr_14/boll_upper…），本仓 enriched 表只有 15 列基础面，
 * 这些指标在此<b>用同一公式现算</b>：均线=收盘滚动均值；布林=MA20±2σ
 * （样本标准差，polars rolling_std 缺省 ddof=1 同口径）；ATR=TR 的
 * EWM(alpha=1/14, adjust=False)（polars ewm_mean 同参）。数值口径与上游
 * 预计算列一致，只是计算发生在读取侧。
 */
public final class PriceLevels {

    private PriceLevels() {
    }

    /** 计算结果：levels 11 组 + series 带状序列 + 现价 + 摘要文本。 */
    public record Result(Map<String, List<Map<String, Object>>> levels,
                         Map<String, Object> series,
                         Double close, String summary) {
    }

    private static final List<String> LEVEL_TYPE_ORDER = List.of(
            "sr", "pivot", "extreme", "boll", "keltner_s", "keltner_m",
            "keltner_l", "atr_stop", "gap", "fib", "round");
    private static final Map<String, String> LEVEL_TYPE_LABELS = Map.ofEntries(
            Map.entry("sr", "压力支撑"), Map.entry("pivot", "枢轴点"),
            Map.entry("extreme", "前高前低"), Map.entry("boll", "布林带"),
            Map.entry("keltner_s", "Keltner短期"), Map.entry("keltner_m", "Keltner中期"),
            Map.entry("keltner_l", "Keltner长期"), Map.entry("atr_stop", "ATR波动通道"),
            Map.entry("gap", "缺口位"), Map.entry("fib", "斐波那契"),
            Map.entry("round", "整数关口"));

    /** 升序 enriched 行 → 全量结果（调用方保证非空；空数据空形状由上层构造）。 */
    public static Result compute(List<EnrichedRow> rows) {
        int n = rows.size();
        double[] high = new double[n];
        double[] low = new double[n];
        double[] close = new double[n];
        double[] volume = new double[n];
        double[] turnover = new double[n];
        for (int i = 0; i < n; i++) {
            EnrichedRow r = rows.get(i);
            high[i] = r.high();
            low[i] = r.low();
            close[i] = r.close();
            volume[i] = r.volume() == null ? 0 : r.volume();
            turnover[i] = r.turnoverRate() == null ? 0 : r.turnoverRate();
        }
        Double[] ma20 = rollingMean(close, 20);
        Double[] ma60 = rollingMean(close, 60);
        Double[] ma120 = rollingMean(close, 120);
        Double[] atr14 = atr(rows);
        Double[] bollStd = rollingStd(close, 20);
        Double[] bollUpper = combine(ma20, bollStd, (m, s) -> m + 2 * s);
        Double[] bollLower = combine(ma20, bollStd, (m, s) -> m - 2 * s);

        Map<String, List<Map<String, Object>>> levels = new LinkedHashMap<>();
        levels.put("sr", supportResistance(high, low, close, volume, turnover));
        levels.put("pivot", pivotPoints(high, low, close));
        levels.put("extreme", extremeLevels(high, low, close));
        levels.put("boll", bollChannel(close, ma20, bollUpper, bollLower));
        levels.put("keltner_s", keltnerBand(close, ma20, atr14, n, 2.0, "短期", "keltner_s"));
        levels.put("keltner_m", keltnerBand(close, ma60, atr14, n, 2.5, "中期", "keltner_m"));
        levels.put("keltner_l", keltnerBand(close, ma120, atr14, n, 3.0, "长期", "keltner_l"));
        levels.put("atr_stop", atrStops(close, atr14));
        levels.put("gap", gapLevels(high, low, close));
        levels.put("fib", fibonacciLevels(high, low, close));
        levels.put("round", roundNumbers(close));

        Map<String, Object> series = series(close, ma20, ma60, ma120, atr14, bollUpper, bollLower);
        Double last = n > 0 && ok(close[n - 1]) ? round2(close[n - 1]) : null;
        return new Result(levels, series, last, summarize(levels, last));
    }

    // ── 1. 压力支撑：筹码分布（换手率衰减，CN109711994A 模型，上游同式） ──

    private static List<Map<String, Object>> supportResistance(
            double[] high, double[] low, double[] close, double[] volume, double[] turnover) {
        int n = close.length;
        List<Map<String, Object>> out = new ArrayList<>();
        if (n < 20) {
            return out;
        }
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            hi = Math.max(hi, high[i]);
            lo = Math.min(lo, low[i]);
        }
        if (!(hi > lo && lo > 0)) {
            return out;
        }
        int bins = 40;
        double step = (hi - lo) / bins;
        double[] edges = new double[bins + 1];
        for (int k = 0; k <= bins; k++) {
            edges[k] = lo + k * step;
        }
        double[] chips = new double[bins];
        for (int i = 0; i < n; i++) {
            double decay = 1.0 - Math.max(0, Math.min(turnover[i], 100.0)) / 100.0;
            if (decay < 1.0) {
                for (int k = 0; k < bins; k++) {
                    chips[k] *= decay;
                }
            }
            double v = volume[i];
            if (v <= 0) {
                continue;
            }
            int kLow = clampBin((int) ((low[i] - lo) / step), bins);
            int kHigh = clampBin((int) ((high[i] - lo) / step), bins);
            if (kHigh < 0 || kLow >= bins) {
                continue;
            }
            kLow = Math.max(kLow, 0);
            kHigh = Math.min(kHigh, bins - 1);
            double share = v / (kHigh - kLow + 1);
            for (int k = kLow; k <= kHigh; k++) {
                chips[k] += share;
            }
        }
        List<Integer> binIds = new ArrayList<>();
        double mean = 0;
        for (int k = 0; k < bins; k++) {
            if (chips[k] > 0) {
                binIds.add(k);
                mean += chips[k];
            }
        }
        if (binIds.isEmpty()) {
            return out;
        }
        mean /= binIds.size();
        double px = close[n - 1];
        int pocPos = 0;
        for (int i = 1; i < binIds.size(); i++) {
            if (chips[binIds.get(i)] > chips[binIds.get(pocPos)]) {
                pocPos = i;
            }
        }
        double pocMid = binMid(edges, binIds.get(pocPos));
        out.add(point(pocMid, "成交密集区(POC)", "sr", side(pocMid, px), "strong", null));
        List<Integer> rest = new ArrayList<>();
        for (int i = 0; i < binIds.size(); i++) {
            if (i != pocPos && chips[binIds.get(i)] > mean) {
                rest.add(i);
            }
        }
        rest.sort((a, b) -> Double.compare(chips[binIds.get(b)], chips[binIds.get(a)]));
        for (int i = 0; i < Math.min(2, rest.size()); i++) {
            double mid = binMid(edges, binIds.get(rest.get(i)));
            out.add(point(mid, "成交密集区", "sr", side(mid, px), "medium", null));
        }
        return out;
    }

    private static int clampBin(int k, int bins) {
        return Math.min(k, bins - 1);
    }

    private static double binMid(double[] edges, int bin) {
        return (edges[bin] + edges[bin + 1]) / 2;
    }

    // ── 2. 枢轴点（经典公式，基准=最后一根K） ──

    private static List<Map<String, Object>> pivotPoints(double[] high, double[] low, double[] close) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (close.length == 0) {
            return out;
        }
        double h = high[high.length - 1], l = low[low.length - 1], c = close[close.length - 1];
        if (!ok(h) || !ok(l) || !ok(c)) {
            return out;
        }
        double p = (h + l + c) / 3;
        double r1 = 2 * p - l, s1 = 2 * p - h;
        double r2 = p + (h - l), s2 = p - (h - l);
        double r3 = h + 2 * (p - l), s3 = l - 2 * (h - p);
        out.add(point(p, "枢轴位 P", "pivot", "neutral", "strong", 0));
        out.add(point(r1, "压力位 R1", "pivot", "resistance", "medium", 1));
        out.add(point(r2, "压力位 R2", "pivot", "resistance", "medium", 2));
        out.add(point(r3, "压力位 R3", "pivot", "resistance", "weak", 3));
        out.add(point(s1, "支撑位 S1", "pivot", "support", "medium", 1));
        out.add(point(s2, "支撑位 S2", "pivot", "support", "medium", 2));
        out.add(point(s3, "支撑位 S3", "pivot", "support", "weak", 3));
        return out;
    }

    // ── 3. 前高前低：60/250 日极值 + 近期 swing 高低点 ──

    private static List<Map<String, Object>> extremeLevels(double[] high, double[] low, double[] close) {
        List<Map<String, Object>> out = new ArrayList<>();
        int n = close.length;
        if (n == 0) {
            return out;
        }
        double px = close[n - 1];
        for (int w : new int[]{60, 250}) {
            if (n < w) {
                continue;
            }
            double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
            for (int i = n - w; i < n; i++) {
                hi = Math.max(hi, high[i]);
                lo = Math.min(lo, low[i]);
            }
            if (ok(hi)) {
                out.add(point(hi, w + "日新高", "extreme", "resistance", "strong", null));
            }
            if (ok(lo)) {
                out.add(point(lo, w + "日新低", "extreme", "support", "strong", null));
            }
        }
        int win = 5;
        if (n > win * 2 && px > 0) {
            List<Double> swingHighs = new ArrayList<>();
            List<Double> swingLows = new ArrayList<>();
            for (int i = win; i < n - win; i++) {
                boolean isHigh = true, isLow = true;
                for (int j = i - win; j <= i + win; j++) {
                    if (high[j] > high[i]) {
                        isHigh = false;
                    }
                    if (low[j] < low[i]) {
                        isLow = false;
                    }
                }
                if (isHigh) {
                    swingHighs.add(high[i]);
                }
                if (isLow) {
                    swingLows.add(low[i]);
                }
            }
            List<Double> aggH = aggregate(swingHighs, 0.01);
            aggH.removeIf(v -> !(v > px * 1.001));
            aggH.sort((a, b) -> Double.compare(Math.abs(a - px), Math.abs(b - px)));
            for (int i = 0; i < Math.min(2, aggH.size()); i++) {
                out.add(point(aggH.get(i), "前高", "extreme", "resistance", "medium", null));
            }
            List<Double> aggL = aggregate(swingLows, 0.01);
            aggL.removeIf(v -> !(v < px * 0.999));
            aggL.sort((a, b) -> Double.compare(Math.abs(a - px), Math.abs(b - px)));
            for (int i = 0; i < Math.min(2, aggL.size()); i++) {
                out.add(point(aggL.get(i), "前低", "extreme", "support", "medium", null));
            }
        }
        return out;
    }

    // ── 4. 波动通道：布林带 + Keltner 三档 ──

    private static List<Map<String, Object>> bollChannel(double[] close, Double[] ma20,
                                                         Double[] bollUpper, Double[] bollLower) {
        List<Map<String, Object>> out = new ArrayList<>();
        int last = close.length - 1;
        if (last < 0 || close[last] <= 0) {
            return out;
        }
        Double bu = bollUpper[last], bl = bollLower[last];
        if (bu == null || bl == null || !ok(bu) || !ok(bl)) {
            return out;
        }
        out.add(point(bu, "布林上轨", "boll", side(bu, close[last]), "medium", null));
        out.add(point(bl, "布林下轨", "boll", side(bl, close[last]), "medium", null));
        Double mid = ma20[last];
        if (mid != null && ok(mid)) {
            out.add(point(mid, "布林中轨", "boll", side(mid, close[last]), "medium", null));
        }
        return out;
    }

    private static List<Map<String, Object>> keltnerBand(double[] close, Double[] ma, Double[] atr,
                                                         int n, double mult, String labelShort, String type) {
        List<Map<String, Object>> out = new ArrayList<>();
        int last = close.length - 1;
        if (n < 20 || atr[last] == null || !ok(atr[last]) || close[last] <= 0) {
            return out;
        }
        Double maVal = ma[last];
        if (maVal == null || !ok(maVal)) {
            return out;
        }
        double upper = maVal + mult * atr[last];
        double lower = maVal - mult * atr[last];
        out.add(point(upper, labelShort + "通道上轨", type, side(upper, close[last]), "medium", null));
        out.add(point(lower, labelShort + "通道下轨", type, side(lower, close[last]), "medium", null));
        return out;
    }

    // ── 5. ATR 波动通道（close ± n×ATR，中性命名） ──

    private static List<Map<String, Object>> atrStops(double[] close, Double[] atr) {
        List<Map<String, Object>> out = new ArrayList<>();
        int last = close.length - 1;
        if (last < 0 || atr[last] == null || !ok(atr[last]) || !ok(close[last])) {
            return out;
        }
        double px = close[last], a = atr[last];
        out.add(point(px + 2 * a, "ATR 上轨(+2)", "atr_stop", "resistance", "medium", null));
        out.add(point(px + 1.5 * a, "ATR 上轨(+1.5)", "atr_stop", "resistance", "weak", null));
        out.add(point(px - 1.5 * a, "ATR 下轨(-1.5)", "atr_stop", "support", "weak", null));
        out.add(point(px - 2 * a, "ATR 下轨(-2)", "atr_stop", "support", "medium", null));
        return out;
    }

    // ── 6. 缺口位（120 日窗口未回补跳空；回补=后续 K 高低区间完全覆盖真空带） ──

    private static List<Map<String, Object>> gapLevels(double[] high, double[] low, double[] close) {
        List<Map<String, Object>> out = new ArrayList<>();
        int n = close.length;
        if (n < 5) {
            return out;
        }
        int start = Math.max(0, n - 120);
        double px = close[n - 1];
        List<double[]> upGaps = new ArrayList<>();   // {形成位(全序列下标), 下沿, 上沿}
        List<double[]> dnGaps = new ArrayList<>();
        for (int i = start + 1; i < n; i++) {
            // 上游同式：四值须全部有效（_ok），0/坏值 K 不产伪缺口
            if (!(ok(high[i]) && ok(low[i]) && ok(high[i - 1]) && ok(low[i - 1]))) {
                continue;
            }
            if (low[i] > high[i - 1]) {
                upGaps.add(new double[]{i, high[i - 1], low[i]});
            } else if (high[i] < low[i - 1]) {
                dnGaps.add(new double[]{i, high[i], low[i - 1]});
            }
        }
        for (double mid : unfilled(upGaps, high, low, n, px)) {
            out.add(point(mid, "向上缺口", "gap", side(mid, px), "medium", null));
        }
        for (double mid : unfilled(dnGaps, high, low, n, px)) {
            out.add(point(mid, "向下缺口", "gap", side(mid, px), "medium", null));
        }
        return out;
    }

    private static List<Double> unfilled(List<double[]> gaps, double[] high, double[] low,
                                         int n, double px) {
        List<Double> mids = new ArrayList<>();
        for (double[] g : gaps) {
            int i = (int) g[0];
            double gLo = g[1], gHi = g[2];
            boolean filled = false;
            for (int j = i + 1; j < n; j++) {
                if (low[j] <= gHi && high[j] >= gLo) {
                    filled = true;
                    break;
                }
            }
            if (!filled) {
                mids.add((gLo + gHi) / 2);
            }
        }
        List<Double> agg = aggregate(mids, 0.005);
        agg.sort((a, b) -> Double.compare(Math.abs(a - px), Math.abs(b - px)));
        return agg.size() > 3 ? agg.subList(0, 3) : agg;
    }

    // ── 7. 斐波那契回撤（近 120 交易日波段） ──

    private static List<Map<String, Object>> fibonacciLevels(double[] high, double[] low, double[] close) {
        List<Map<String, Object>> out = new ArrayList<>();
        int n = close.length;
        if (n < 10) {
            return out;
        }
        int start = Math.max(0, n - 120);
        double px = close[n - 1];
        int hiPos = start, loPos = start;
        for (int i = start; i < n; i++) {
            if (high[i] > high[hiPos]) {
                hiPos = i;
            }
            if (low[i] < low[loPos]) {
                loPos = i;
            }
        }
        double hiVal = high[hiPos], loVal = low[loPos];
        if (!ok(hiVal) || !ok(loVal) || hiVal <= loVal) {
            return out;
        }
        double[] ratios = {0.236, 0.382, 0.5, 0.618, 0.786};
        double rng = hiVal - loVal;
        boolean upTrend = hiPos > loPos;
        for (double r : ratios) {
            double val = upTrend ? hiVal - rng * r : loVal + rng * r;
            out.add(point(val, "Fib " + String.format(Locale.ROOT, "%.1f", r * 100) + "%",
                    "fib", side(val, px), "medium", null));
        }
        return out;
    }

    // ── 8. 整数关口（按价格量级自适应步长，距现价 ≥1%） ──

    private static List<Map<String, Object>> roundNumbers(double[] close) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (close.length == 0 || !ok(close[close.length - 1])) {
            return out;
        }
        double px = close[close.length - 1];
        double step;
        if (px < 10) {
            step = 0.5;
        } else if (px < 20) {
            step = 1.0;
        } else if (px < 100) {
            step = 5.0;
        } else if (px < 500) {
            step = 10.0;
        } else {
            step = 50.0;
        }
        double lo = px * 0.9, hi = px * 1.1;
        List<Double> candidates = new ArrayList<>();
        double v = Math.floor(lo / step + 1e-9) * step;
        if (v < lo) {
            v += step;
        }
        for (; v <= hi; v += step) {
            if (v > 0) {
                candidates.add(round2(v));
            }
        }
        candidates.sort((a, b) -> Double.compare(Math.abs(a - px), Math.abs(b - px)));
        int taken = 0;
        for (double c : candidates) {
            if (taken >= 8) {
                break;
            }
            if (Math.abs(c - px) / px < 0.01) {
                continue;
            }
            taken++;
            out.add(point(c, "整数关口 " + trimNumber(c), "round", side(c, px), "weak", null));
        }
        return out;
    }

    // ── 逐日带状序列（前端画曲线） ──

    private static Map<String, Object> series(double[] close, Double[] ma20, Double[] ma60,
                                              Double[] ma120, Double[] atr,
                                              Double[] bollUpper, Double[] bollLower) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (close.length == 0) {
            return out;
        }
        Map<String, Object> boll = new LinkedHashMap<>();
        boll.put("upper", toFloatList(bollUpper));
        boll.put("lower", toFloatList(bollLower));
        boll.put("mid", toFloatList(ma20));
        out.put("boll", boll);
        out.put("keltner_s", channel(ma20, atr, 2.0));
        out.put("keltner_m", channel(ma60, atr, 2.5));
        out.put("keltner_l", channel(ma120, atr, 3.0));
        Map<String, Object> atrMap = new LinkedHashMap<>();
        Double[] stopLoss = new Double[close.length];
        Double[] takeProfit = new Double[close.length];
        for (int i = 0; i < close.length; i++) {
            if (atr[i] != null) {
                stopLoss[i] = close[i] - 2 * atr[i];
                takeProfit[i] = close[i] + 2 * atr[i];
            }
        }
        atrMap.put("stop_loss", toFloatList(stopLoss));
        atrMap.put("take_profit", toFloatList(takeProfit));
        out.put("atr", atrMap);
        return out;
    }

    private static Map<String, Object> channel(Double[] ma, Double[] atr, double mult) {
        Double[] upper = new Double[ma.length];
        Double[] lower = new Double[ma.length];
        for (int i = 0; i < ma.length; i++) {
            if (ma[i] != null && atr[i] != null) {
                upper[i] = ma[i] + mult * atr[i];
                lower[i] = ma[i] - mult * atr[i];
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("upper", toFloatList(upper));
        m.put("lower", toFloatList(lower));
        return m;
    }

    private static List<Object> toFloatList(Double[] values) {
        List<Object> out = new ArrayList<>(values.length);
        for (Double v : values) {
            out.add(v == null || !Double.isFinite(v) ? null : round2(v));
        }
        return out;
    }

    // ── 指标现算（与上游预计算列同公式） ──

    private static Double[] rollingMean(double[] x, int window) {
        Double[] out = new Double[x.length];
        double sum = 0;
        for (int i = 0; i < x.length; i++) {
            sum += x[i];
            if (i >= window) {
                sum -= x[i - window];
            }
            if (i >= window - 1) {
                out[i] = sum / window;
            }
        }
        return out;
    }

    /** 样本标准差（ddof=1，polars rolling_std 缺省同口径）。 */
    private static Double[] rollingStd(double[] x, int window) {
        Double[] out = new Double[x.length];
        for (int i = window - 1; i < x.length; i++) {
            double mean = 0;
            for (int j = i - window + 1; j <= i; j++) {
                mean += x[j];
            }
            mean /= window;
            double acc = 0;
            for (int j = i - window + 1; j <= i; j++) {
                acc += (x[j] - mean) * (x[j] - mean);
            }
            out[i] = Math.sqrt(acc / (window - 1));
        }
        return out;
    }

    /** TR → EWM(alpha=1/14, adjust=False)（polars ewm_mean 同参，首值=首TR）。 */
    private static Double[] atr(List<EnrichedRow> rows) {
        int n = rows.size();
        Double[] out = new Double[n];
        double alpha = 1.0 / 14;
        Double prevClose = null;
        Double ewm = null;
        for (int i = 0; i < n; i++) {
            EnrichedRow r = rows.get(i);
            double tr = r.high() - r.low();
            if (prevClose != null) {
                tr = Math.max(tr, Math.max(Math.abs(r.high() - prevClose), Math.abs(r.low() - prevClose)));
            }
            ewm = ewm == null ? tr : ewm * (1 - alpha) + tr * alpha;
            out[i] = ewm;
            prevClose = r.close();
        }
        return out;
    }

    private interface PairOp {
        double apply(double a, double b);
    }

    private static Double[] combine(Double[] a, Double[] b, PairOp op) {
        Double[] out = new Double[a.length];
        for (int i = 0; i < a.length; i++) {
            if (a[i] != null && b[i] != null) {
                out[i] = op.apply(a[i], b[i]);
            }
        }
        return out;
    }

    // ── 通用工具（上游 _ok/_side/_aggregate_levels/round 同语义） ──

    /** 数值有效：有限且 >0（上游 _ok）。 */
    private static boolean ok(double v) {
        return Double.isFinite(v) && v > 0;
    }

    private static String side(double level, double close) {
        if (level > close * 1.001) {
            return "resistance";
        }
        if (level < close * 0.999) {
            return "support";
        }
        return "neutral";
    }

    /** 相近价位聚合（±tol 归并到最新值，上游 _aggregate_levels）。 */
    private static List<Double> aggregate(List<Double> values, double tol) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        List<Double> out = new ArrayList<>();
        for (double v : sorted) {
            if (!out.isEmpty() && Math.abs(v - out.get(out.size() - 1)) / out.get(out.size() - 1) <= tol) {
                out.set(out.size() - 1, v);
            } else {
                out.add(v);
            }
        }
        return out;
    }

    private static Map<String, Object> point(double value, String label, String type,
                                             String strengthSide, String strength, Integer rank) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("value", round2(value));
        m.put("label", label);
        m.put("type", type);
        m.put("side", strengthSide);
        m.put("strength", strength);
        if (rank != null) {
            m.put("rank", rank);
        }
        return m;
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    /** Python %g 风格数字（去尾零：12.0→"12"、7.50→"7.5"）。 */
    private static String trimNumber(double v) {
        String s = String.format(Locale.ROOT, "%.2f", v);
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    /** 摘要文本（AI 提示词/前端副标题；上游 summarize_levels 同形状）。 */
    private static String summarize(Map<String, List<Map<String, Object>>> levels, Double close) {
        if (close == null) {
            return "无价位数据";
        }
        List<String> parts = new ArrayList<>();
        parts.add(String.format(Locale.ROOT, "当前价 %.2f", close));
        for (String key : LEVEL_TYPE_ORDER) {
            List<Map<String, Object>> pts = levels.getOrDefault(key, List.of());
            if (pts.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> ranked = new ArrayList<>(pts);
            ranked.sort((a, b) -> Double.compare(
                    Math.abs(((Number) a.get("value")).doubleValue() - close),
                    Math.abs(((Number) b.get("value")).doubleValue() - close)));
            List<String> desc = new ArrayList<>();
            for (Map<String, Object> p : ranked.subList(0, Math.min(2, ranked.size()))) {
                desc.add(p.get("label") + "=" + p.get("value"));
            }
            parts.add(LEVEL_TYPE_LABELS.get(key) + ": " + String.join("、", desc));
        }
        return String.join(" · ", parts);
    }
}
