package com.cosine.stock.domain.strategy;

import com.cosine.stock.domain.backtest.NumericCompat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * composite 组合合并器——策略与回测共用的纯函数（上游 app/strategy/composite.py
 * 的 Java 形态；两入口必须共享同一口径，否则「策略与回测不同逻辑」）。
 *
 * <p>合并语义（首版，上游同构）：
 * <ul>
 *   <li><b>entry</b>：union=任一子命中即入选；intersect=Σ(children) ≥ min_confirm
 *       （min_confirm ≤ 0 视为全部子策略，&gt;0 取 max(值,1)）。</li>
 *   <li><b>exit（回测）</b>：来源投影。每个子策略的 exit 仅在它自己 entry 后的
 *       持仓窗口内生效（窗口由 max_hold 封顶），避免「B 的退出信号平掉 A 的仓位」
 *       ——投影在合并器（撮合前）解决，撮合层零改动。</li>
 *   <li><b>score</b>：各子内部按 score 降序<b>排名归一</b>到 [0,1]（最优=1、单候选/
 *       无 score=中性 0.5），命中子策略间按权重加权融合 ×100。排名是相对位置，
 *       跨子策略天然可比，不依赖各子 per-strategy 的 min-max 量纲。</li>
 * </ul>
 *
 * <p>两入口与上游一致地共享同一套归一口径，但权重全零的退化分支沿用上游各自
 * 实现：回测合并（merge_signal_matrices）safe_sum=1 → 融合分 0；选股合并
 * （merge_results）退化为均等加权。
 */
public final class CompositeMerge {

    /** 子策略无 score 或单候选（无法排名）时的中性分，不污染融合结果。 */
    public static final double NEUTRAL_NORM = 0.5;

    private CompositeMerge() {
    }

    /** 回测合并产物：合并 entry/exit 掩码 + 融合 score 列（仅 merged entry 行非零）。 */
    public record MergedSignals(boolean[] entry, boolean[] exit, double[] score) {
    }

    /** intersect 模式的有效确认数（min_confirm ≤ 0 → 全部子策略；&gt;0 → max(值,1)）。 */
    public static int effectiveMin(int minConfirm, int nChildren) {
        return minConfirm > 0 ? Math.max(minConfirm, 1) : nChildren;
    }

    /**
     * 回测合并（上游 merge_signal_matrices 的平铺行空间形态）。
     *
     * @param rowCount           行数（(date, symbol) 升序平铺）
     * @param childEntries       各子 entry 掩码（顺序与 weights 对齐）
     * @param childExits         各子 exit 掩码
     * @param childScores        各子 score 列（未写行=0，视作有限值参与排名）
     * @param weights            各子权重（≥ 0）
     * @param mergeMode          "union" | "intersect"（其余值 fail-closed 拒绝——
     *                           上游静默退 union，本仓选择显式报错暴露上游缺陷面）
     * @param minConfirm         intersect 最少确认数（≤ 0 → 全部）
     * @param maxHold            退出投影窗口封顶（执行期 ≤0 视为 1）
     * @param rowIndicesBySymbol per-symbol 行号（date 升序——持仓窗口前向填充按
     *                           symbol 边界截断，不跨标的泄漏）
     * @param rowsByDate         逐日行号组（组内 symbol 升序——排名归一按日截面）
     */
    public static MergedSignals mergeSignals(int rowCount,
                                             List<boolean[]> childEntries,
                                             List<boolean[]> childExits,
                                             List<double[]> childScores,
                                             double[] weights,
                                             String mergeMode,
                                             int minConfirm,
                                             int maxHold,
                                             Map<String, List<Integer>> rowIndicesBySymbol,
                                             List<List<Integer>> rowsByDate) {
        int n = childEntries.size();
        if (n == 0) {
            return new MergedSignals(new boolean[rowCount], new boolean[rowCount],
                    new double[rowCount]);
        }
        if (childExits.size() != n || childScores.size() != n || weights.length != n) {
            throw new IllegalArgumentException("composite children arrays misaligned: "
                    + n + " entries, " + childExits.size() + " exits, "
                    + childScores.size() + " scores, " + weights.length + " weights");
        }
        boolean intersect = "intersect".equals(mergeMode);
        if (!intersect && !"union".equals(mergeMode)) {
            throw new IllegalArgumentException(
                    "merge_mode must be union or intersect: " + mergeMode);
        }
        int effectiveMin = effectiveMin(minConfirm, n);

        // ── entry：逐子命中计数 → 并/交 ──
        int[] confirm = new int[rowCount];
        for (boolean[] entry : childEntries) {
            for (int row = 0; row < rowCount; row++) {
                if (entry[row]) {
                    confirm[row]++;
                }
            }
        }
        boolean[] mergedEntry = new boolean[rowCount];
        for (int row = 0; row < rowCount; row++) {
            mergedEntry[row] = intersect ? confirm[row] >= effectiveMin : confirm[row] >= 1;
        }

        // ── exit 来源投影：子 exit 仅在自身持仓窗口内生效 ──
        int cap = Math.max(maxHold, 1);
        boolean[] mergedExit = new boolean[rowCount];
        for (int i = 0; i < n; i++) {
            boolean[] entry = childEntries.get(i);
            boolean[] exit = childExits.get(i);
            boolean[] hold = new boolean[rowCount];
            for (List<Integer> symbolRows : rowIndicesBySymbol.values()) {
                int streak = 0;
                for (int row : symbolRows) {
                    if (entry[row]) {
                        streak = cap;
                    }
                    hold[row] = streak > 0;
                    if (streak > 0) {
                        streak--;
                    }
                }
            }
            for (int row = 0; row < rowCount; row++) {
                if (exit[row] && hold[row]) {
                    mergedExit[row] = true;
                }
            }
        }

        // ── score：逐子逐日截面排名归一 → 命中子间权重融合 ──
        double[] blended = new double[rowCount];
        double[] weightSum = new double[rowCount];
        double[] norm = new double[rowCount];
        for (int i = 0; i < n; i++) {
            Arrays.fill(norm, 0.0);
            boolean[] entry = childEntries.get(i);
            double[] raw = childScores.get(i);
            for (List<Integer> dayRows : rowsByDate) {
                List<Integer> hitRows = new ArrayList<>(dayRows.size());
                for (int row : dayRows) {
                    if (entry[row] && Double.isFinite(raw[row])) {
                        hitRows.add(row);
                    }
                }
                int size = hitRows.size();
                if (size == 0) {
                    continue;
                }
                if (size <= 1) {
                    norm[hitRows.get(0)] = NEUTRAL_NORM;
                    continue;
                }
                // 降序稳定排名（hitRows 已是日内 symbol 升序——上游 argsort stable
                // 作用于资产序，同构）：最优=1、最差=0
                hitRows.sort((a, b) -> Double.compare(raw[b], raw[a]));
                for (int rank = 0; rank < size; rank++) {
                    norm[hitRows.get(rank)] = 1.0 - (double) rank / (size - 1);
                }
            }
            for (int row = 0; row < rowCount; row++) {
                if (entry[row] && norm[row] > 0.0) {
                    blended[row] += norm[row] * weights[i];
                    weightSum[row] += weights[i];
                }
            }
        }
        double[] score = new double[rowCount];
        for (int row = 0; row < rowCount; row++) {
            if (mergedEntry[row]) {
                double safeSum = weightSum[row] > 0 ? weightSum[row] : 1.0;
                score[row] = blended[row] / safeSum * 100.0;
            }
        }
        return new MergedSignals(mergedEntry, mergedExit, score);
    }

    /**
     * 选股合并（上游 merge_results 同构）：按 symbol 聚合各子命中，标准化排名
     * 加权融合 score（×100，4 位舍入对齐 TSP）。
     *
     * @param childScores 各子的 symbol → 原始 score（null 值 = 命中但无 score →
     *                    中性分；键集 = 命中 universe）
     * @return symbol → 融合分（仅通过并/交准入的 symbol；升序无关，按传入序）
     */
    public static Map<String, Double> mergeResults(List<Map<String, Double>> childScores,
                                                   double[] weights,
                                                   String mergeMode,
                                                   int minConfirm) {
        int n = childScores.size();
        Map<String, Double> fused = new LinkedHashMap<>();
        if (n == 0) {
            return fused;
        }
        if (weights.length != n) {
            throw new IllegalArgumentException("composite children weights misaligned: "
                    + n + " children, " + weights.length + " weights");
        }
        boolean intersect = "intersect".equals(mergeMode);
        if (!intersect && !"union".equals(mergeMode)) {
            throw new IllegalArgumentException(
                    "merge_mode must be union or intersect: " + mergeMode);
        }
        int effectiveMin = effectiveMin(minConfirm, n);

        // 各子的 symbol → 排名归一 score（排名基于子内部原始 score 降序；单候选或
        // 无 score 用中性分——与回测合并同一中性口径，两条路径同日同标的同评分）
        List<Map<String, Double>> perChildNorm = new ArrayList<>(n);
        for (Map<String, Double> scores : childScores) {
            Map<String, Double> norm = new LinkedHashMap<>();
            // 排名 universe = 有分 symbol（无分命中直接中性分，不参与排名——上游
            // scores dict 与 rows 补中性分两路分开）；并列分按 symbol 升序（上游
            // set 序不定，本仓取确定性序）
            List<String> scored = new ArrayList<>();
            for (Map.Entry<String, Double> e : scores.entrySet()) {
                if (e.getValue() != null) {
                    scored.add(e.getKey());
                }
            }
            scored.sort((a, b) -> {
                int byValue = Double.compare(scores.get(b), scores.get(a));
                return byValue != 0 ? byValue : a.compareTo(b);
            });
            for (Map.Entry<String, Double> e : scores.entrySet()) {
                if (e.getValue() == null) {
                    norm.put(e.getKey(), NEUTRAL_NORM);
                }
            }
            int count = scored.size();
            for (int rank = 0; rank < count; rank++) {
                String sym = scored.get(rank);
                norm.put(sym, count <= 1
                        ? NEUTRAL_NORM
                        : 1.0 - (double) rank / (count - 1));
            }
            perChildNorm.add(norm);
        }

        // 入围 universe + 各 symbol 命中子索引 → 并/交准入 → 权重融合
        Map<String, List<Integer>> hitsBySymbol = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            for (String sym : childScores.get(i).keySet()) {
                hitsBySymbol.computeIfAbsent(sym, k -> new ArrayList<>()).add(i);
            }
        }
        for (Map.Entry<String, List<Integer>> entry : hitsBySymbol.entrySet()) {
            List<Integer> hits = entry.getValue();
            if (intersect && hits.size() < effectiveMin) {
                continue;
            }
            double total = 0.0;
            double blended = 0.0;
            for (int i : hits) {
                double w = weights[i];
                total += w;
                blended += w * perChildNorm.get(i).get(entry.getKey());
            }
            if (total <= 0) {
                // 全部命中子权重为 0：退化为均等（上游 merge_results 同款）
                total = hits.size();
                for (int i : hits) {
                    blended += perChildNorm.get(i).get(entry.getKey());
                }
            }
            fused.put(entry.getKey(),
                    NumericCompat.pyRound(
                            blended / total * 100.0, 4));
        }
        return fused;
    }
}
