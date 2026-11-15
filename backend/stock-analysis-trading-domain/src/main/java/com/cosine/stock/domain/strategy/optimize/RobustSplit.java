package com.cosine.stock.domain.strategy.optimize;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * 稳健优化数学核（§四十三，上游 robust_optimizer.py 纯数学段逐语义移植）：
 * K 个互不重叠验证窗的日历等分（余数摊前面的段）、稳健分
 * {@code R = 0.6×median + 0.4×worst}（中位扛单段运气、最差段惩罚「只在一段
 * 行情好用」）、各段冠军收敛度诊断（免费：阶段一已持有得分矩阵）、冠军网格
 * 邻域高原判据（零额外回测）。
 */
public final class RobustSplit {

    /** 验证段数允许范围：2 段已可算中位/最差，上限 6 防过度切碎（统计噪声放大）。 */
    public static final int K_SEGMENTS_MIN = 2;
    public static final int K_SEGMENTS_MAX = 6;
    /** 每段最短自然日数：短于此统计意义不足，直接拒绝切窗。 */
    public static final int MIN_SEGMENT_DAYS = 14;

    private RobustSplit() {
    }

    public record Window(LocalDate start, LocalDate end) {
    }

    /** 区间等分为 k 个互不重叠验证段（按自然日，余数摊给前面的段）。 */
    public static List<Window> splitValidationWindows(LocalDate start, LocalDate end, int k) {
        if (k < K_SEGMENTS_MIN || k > K_SEGMENTS_MAX) {
            throw new IllegalArgumentException(
                    "验证段数必须在 " + K_SEGMENTS_MIN + "-" + K_SEGMENTS_MAX + " 之间 (当前 " + k + ")");
        }
        int span = (int) (end.toEpochDay() - start.toEpochDay()) + 1;
        if (span < k * MIN_SEGMENT_DAYS) {
            throw new IllegalArgumentException(
                    "区间太短: " + span + " 自然日切不出 " + k + " 个 ≥" + MIN_SEGMENT_DAYS
                            + " 天的验证段; 请扩大区间或减少段数");
        }
        List<Window> windows = new ArrayList<>();
        int base = span / k;
        int rem = span % k;
        LocalDate cursor = start;
        for (int i = 0; i < k; i++) {
            int length = base + (i < rem ? 1 : 0);
            LocalDate segEnd = cursor.plusDays(length - 1L);
            windows.add(new Window(cursor, segEnd));
            cursor = segEnd.plusDays(1);
        }
        return windows;
    }

    /** 稳健分组（上游 robust_score）：None/非有限按最差计入。 */
    public record RobustScore(Double median, Double worst, Double spread, double score) {
    }

    /** K 段得分 → 稳健分：R = 0.6×median + 0.4×worst；全坏 → score=-inf 其余 null。 */
    public static RobustScore robustScore(List<Double> values) {
        List<Double> finite = new ArrayList<>();
        for (Double v : values) {
            if (v != null && !v.isNaN() && !v.isInfinite()) {
                finite.add(v);
            }
        }
        if (finite.isEmpty()) {
            return new RobustScore(null, null, null, Double.NEGATIVE_INFINITY);
        }
        List<Double> s = new ArrayList<>(finite);
        s.sort(Double::compare);
        int n = s.size();
        double median = n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2.0;
        double worst = s.get(0);
        double spread = s.get(n - 1) - s.get(0);
        return new RobustScore(median, worst, spread, 0.6 * median + 0.4 * worst);
    }

    /**
     * 各验证段 argmax 冠军收敛度诊断（上游 champion_convergence）：段冠军同组 →
     * 参数可信；散落 → 策略参数不稳定。行取值经 {@code paramsOf}/{@code valueOf}
     * 缝（编排层从结果行提取 params 与段 OOS 值），除名/出错行跳过。
     */
    public record Champion(int segment, Map<String, Object> params, double objectiveRaw) {
    }

    public static Map<String, Object> championConvergence(
            List<Map<String, Object>> rows, int k, String direction, String objective,
            Function<Map<String, Object>, Map<String, Object>> paramsOf,
            Function<Map<String, Object>, List<Double>> oosValuesOf,
            Function<Map<String, Object>, Boolean> skipOf) {
        List<Map<String, Object>> champions = new ArrayList<>();
        for (int i = 0; i < k; i++) {
            champions.add(null);
        }
        for (Map<String, Object> row : rows) {
            if (skipOf.apply(row)) {
                continue;
            }
            List<Double> oos = oosValuesOf.apply(row);
            if (oos == null) {
                continue;
            }
            for (int i = 0; i < oos.size() && i < k; i++) {
                Double v = oos.get(i);
                if (v == null) {
                    continue;
                }
                double norm = "min".equals(direction) ? -v : v;
                Map<String, Object> cur = champions.get(i);
                boolean better = cur == null
                        || norm > normOf(((Number) cur.get("_v")).doubleValue(), direction);
                if (better) {
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("params", paramsOf.apply(row));
                    c.put("_v", v);
                    champions.set(i, c);
                }
            }
        }
        List<String> keys = new ArrayList<>();
        for (Map<String, Object> c : champions) {
            if (c != null) {
                keys.add(paramsKey((Map<String, Object>) c.get("params")));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (keys.isEmpty()) {
            out.put("label", "no_data");
            out.put("champions", List.of());
            out.put("max_count", 0);
            out.put("k", k);
            return out;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String key : keys) {
            counts.merge(key, 1, Integer::sum);
        }
        int maxCount = counts.values().stream().max(Integer::compare).orElse(0);
        String label = maxCount == keys.size() && keys.size() == k ? "unanimous"
                : maxCount > k / 2.0 ? "majority" : "scattered";
        List<Map<String, Object>> champOut = new ArrayList<>();
        for (int i = 0; i < champions.size(); i++) {
            Map<String, Object> c = champions.get(i);
            if (c == null) {
                continue;
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("segment", i);
            e.put("params", c.get("params"));
            e.put("objective_raw", ((Number) c.get("_v")).doubleValue());
            champOut.add(e);
        }
        out.put("label", label);
        out.put("champions", champOut);
        out.put("max_count", maxCount);
        out.put("k", k);
        out.put("objective", objective);
        return out;
    }

    private static double normOf(double v, String direction) {
        return "min".equals(direction) ? -v : v;
    }

    /** 参数组稳定键（上游 _key：sorted id=value 用 | 连接）。 */
    public static String paramsKey(Map<String, Object> params) {
        TreeMap<String, Object> sorted = new TreeMap<>(params);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> e : sorted.entrySet()) {
            if (sb.length() > 0) {
                sb.append('|');
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * 冠军网格邻域高原判据（上游 neighborhood_plateau）：邻居 = 恰一个参数沿网格
     * 移动一步；衰减 ≤ tol 的邻居占比高 → 高原（参数不敏感），全大幅衰减 → 孤峰
     * （过拟合警报）。tol = tol_pct × max(|冠军分|, 全体合格分极差)——负值目标
     * （回撤类）同样成立。邻居全坏 → isolated。
     */
    public static Map<String, Object> neighborhoodPlateau(
            List<Map<String, Object>> rows, Map<String, Object> bestParams, Double bestScore,
            Function<Map<String, Object>, Double> scoreOf,
            Function<Map<String, Object>, Boolean> skipOf,
            double tolPct) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (bestParams == null || bestParams.isEmpty() || bestScore == null
                || bestScore == Double.NEGATIVE_INFINITY) {
            return null;
        }
        // 网格候选值顺序：rows 为笛卡尔积序，首次出现序即候选序（expandParamGrid 保序）
        Map<String, List<Object>> order = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> params = (Map<String, Object>) r.get("params");
            if (params == null) {
                continue;
            }
            for (Map.Entry<String, Object> e : params.entrySet()) {
                List<Object> vals = order.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
                if (!vals.contains(e.getValue())) {
                    vals.add(e.getValue());
                }
            }
        }
        List<Map<String, Object>> neighbors = new ArrayList<>();
        for (Map.Entry<String, List<Object>> e : order.entrySet()) {
            String p = e.getKey();
            List<Object> vals = e.getValue();
            if (!bestParams.containsKey(p) || vals.size() < 2) {
                continue;
            }
            int i = vals.indexOf(bestParams.get(p));
            for (int j : new int[] {i - 1, i + 1}) {
                if (j < 0 || j >= vals.size()) {
                    continue;
                }
                Map<String, Object> cand = new LinkedHashMap<>(bestParams);
                cand.put(p, vals.get(j));
                Map<String, Object> row = findRow(rows, cand);
                if (row == null) {
                    continue;
                }
                Boolean disqualified = (Boolean) row.get("disqualified");
                String error = (String) row.get("error");
                Double score = scoreOf.apply(row);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("params", cand);
                entry.put("score", score);
                entry.put("disqualified", Boolean.TRUE.equals(disqualified));
                entry.put("error", error);
                boolean usable = score != null && score != Double.NEGATIVE_INFINITY
                        && !Boolean.TRUE.equals(disqualified)
                        && (error == null || error.isEmpty());
                if (usable) {
                    entry.put("decay", bestScore - score);
                }
                neighbors.add(entry);
            }
        }
        List<Map<String, Object>> valid = new ArrayList<>();
        for (Map<String, Object> n : neighbors) {
            if (n.containsKey("decay")) {
                valid.add(n);
            }
        }
        if (valid.isEmpty()) {
            out.put("label", "isolated");
            out.put("ratio", null);
            out.put("neighbors", neighbors);
            out.put("tolerance", null);
            out.put("n_valid", 0);
            return out;
        }
        List<Double> finiteScores = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Double s = scoreOf.apply(r);
            if (s != null && s != Double.NEGATIVE_INFINITY) {
                finiteScores.add(s);
            }
        }
        double maxFinite = finiteScores.stream().max(Double::compare).orElse(0.0);
        double minFinite = finiteScores.stream().min(Double::compare).orElse(0.0);
        double scale = Math.max(Math.abs(bestScore), maxFinite - minFinite);
        double tol = tolPct * scale;
        long within = valid.stream().filter(n -> (Double) n.get("decay") <= tol).count();
        double ratio = (double) within / valid.size();
        String label = ratio >= 0.6 ? "plateau" : ratio > 0 ? "slope" : "peak";
        out.put("label", label);
        out.put("ratio", Math.round(ratio * 1.0e4) / 1.0e4);
        out.put("neighbors", neighbors);
        out.put("tolerance", Math.round(tol * 1.0e6) / 1.0e6);
        out.put("n_valid", valid.size());
        return out;
    }

    private static Map<String, Object> findRow(List<Map<String, Object>> rows,
                                               Map<String, Object> params) {
        String key = paramsKey(params);
        for (Map<String, Object> r : rows) {
            Map<String, Object> p = (Map<String, Object>) r.get("params");
            if (p != null && paramsKey(p).equals(key)) {
                return r;
            }
        }
        return null;
    }
}
