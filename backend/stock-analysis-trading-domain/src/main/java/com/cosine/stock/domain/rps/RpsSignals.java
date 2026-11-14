package com.cosine.stock.domain.rps;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 轮动信号预计算（RPS-501；上游 services/concept_rotation_analyzer.py
 * {@code _compute_rotation_signals} 直移）：从维度涨幅排名矩阵提炼
 * 主线/新晋/退潮/机构/游资五族信号，供 AI 轮动分析的 prompt 块。
 *
 * <p>排名口径：排名 = 该日在列中的索引 + 1（列各自降序，越小越强）；
 * ranks 时间方向左老右新（ranks[0]=最早日）；缺失日按日期归位补
 * (999, 0.0)——补位必须落在缺席的那一天，一律追加到末尾会把「只在最近
 * 几日上榜」的新晋成员读成退潮（上游注释原话）。
 */
public final class RpsSignals {

    private RpsSignals() {
    }

    /** 每类信号最多取多少个成员喂给 AI（控制 token，上游 _TOP_N）。 */
    public static final int TOP_N = 8;

    /** 缺失日的占位排名（上游 999；展示层转 "—"）。 */
    public static final int MISSING_RANK = 999;

    /** 单成员信号（上游 _stats + concept 字段）。 */
    public record SignalItem(String name, List<Integer> ranks, List<Double> pcts,
                             double avgRank, double rankStd) {
    }

    public record Families(List<SignalItem> persistentLeaders,
                           List<SignalItem> rising,
                           List<SignalItem> fading,
                           List<SignalItem> institutional,
                           List<SignalItem> hotMoney) {
    }

    /** 矩阵单元格（成员名 + 当日平均涨幅小数；列各自降序由调用方保证）。 */
    public record Cell(String name, double pct) {
    }

    /**
     * 从排名矩阵计算五族轮动信号。dates 为最新在最前（与矩阵 dates 一致）；
     * columns 键为日期串、值为该日 (成员, 涨幅) 列表。
     */
    public static Families compute(List<String> datesNewestFirst,
                                   Map<String, List<Cell>> columns) {
        if (datesNewestFirst == null || datesNewestFirst.isEmpty()
                || columns == null || columns.isEmpty()) {
            return new Families(List.of(), List.of(), List.of(), List.of(), List.of());
        }
        // 按时间正序（左老右新）处理
        List<String> datesAsc = new ArrayList<>(datesNewestFirst);
        Collections.reverse(datesAsc);

        // 每个成员在各日期的 (排名, 涨幅)；排名 = 列内索引 + 1
        Map<String, Map<String, Cell>> memberByDate = new LinkedHashMap<>();
        for (String d : datesAsc) {
            List<Cell> col = columns.getOrDefault(d, List.of());
            for (int i = 0; i < col.size(); i++) {
                Cell cell = col.get(i);
                memberByDate.computeIfAbsent(cell.name(), k -> new LinkedHashMap<>())
                        .put(d, new Cell(cell.name(), i + 1));
            }
        }
        // 涨幅另查原始列（上面构造把排名写进了 pct 位）
        Map<String, Map<String, Double>> pctByDate = new LinkedHashMap<>();
        for (String d : datesAsc) {
            for (Cell cell : columns.getOrDefault(d, List.of())) {
                pctByDate.computeIfAbsent(cell.name(), k -> new LinkedHashMap<>())
                        .put(d, cell.pct());
            }
        }

        List<SignalItem> persistent = new ArrayList<>();
        List<SignalItem> rising = new ArrayList<>();
        List<SignalItem> fading = new ArrayList<>();
        List<SignalItem> institutional = new ArrayList<>();
        List<SignalItem> hotMoney = new ArrayList<>();

        for (Map.Entry<String, Map<String, Cell>> e : memberByDate.entrySet()) {
            String name = e.getKey();
            Map<String, Cell> byDate = e.getValue();
            // 缺失日按日期归位补 (999, 0.0)
            List<Integer> ranks = new ArrayList<>();
            List<Double> pcts = new ArrayList<>();
            for (String d : datesAsc) {
                Cell cell = byDate.get(d);
                ranks.add(cell == null ? MISSING_RANK : (int) cell.pct());
                pcts.add(pctByDate.getOrDefault(name, Map.of()).getOrDefault(d, 0.0));
            }

            double avg = avg(ranks);
            double std = Math.sqrt(variance(ranks, avg));
            SignalItem item = new SignalItem(name,
                    List.copyOf(ranks),
                    pcts.stream().map(RpsSignals::round4).toList(),
                    round1(avg), round1(std));
            int latestRank = ranks.get(ranks.size() - 1);
            int earliestRank = ranks.get(0);
            List<Integer> recent = ranks.subList(ranks.size() - Math.min(3, ranks.size()), ranks.size());
            double recentAvg = avg(recent);

            // 主线：近期稳居前 10
            if (recentAvg <= 10 && latestRank <= 10) {
                persistent.add(item);
            }
            // 新晋：早期排名靠后(>30)，最新冲进前 20，跃升幅度大
            int jump = earliestRank - latestRank;
            if (earliestRank > 30 && latestRank <= 20 && jump >= 20) {
                rising.add(item);
            }
            // 退潮：早期排名靠前(≤10)，最新滑落到 30 外
            int drop = latestRank - earliestRank;
            if (earliestRank <= 10 && latestRank > 30 && drop >= 20) {
                fading.add(item);
            }
            // 机构：排名标准差小且平均排名靠前（稳定强势）
            if (std <= 5 && avg <= 20) {
                institutional.add(item);
            }
            // 游资：排名标准差大（波动剧烈）
            if (std >= 20) {
                hotMoney.add(item);
            }
        }

        persistent.sort(Comparator.comparingDouble(SignalItem::avgRank));
        rising.sort(Comparator.comparingInt(
                (SignalItem x) -> x.ranks().get(0) - x.ranks().get(x.ranks().size() - 1)).reversed());
        fading.sort(Comparator.comparingInt(
                (SignalItem x) -> x.ranks().get(x.ranks().size() - 1) - x.ranks().get(0)).reversed());
        institutional.sort(Comparator.comparingDouble(SignalItem::rankStd)
                .thenComparingDouble(SignalItem::avgRank));
        hotMoney.sort(Comparator.comparingDouble(SignalItem::rankStd).reversed());

        return new Families(
                persistent.subList(0, Math.min(TOP_N, persistent.size())),
                rising.subList(0, Math.min(TOP_N, rising.size())),
                fading.subList(0, Math.min(TOP_N, fading.size())),
                institutional.subList(0, Math.min(TOP_N, institutional.size())),
                hotMoney.subList(0, Math.min(TOP_N, hotMoney.size())));
    }

    private static double avg(List<Integer> values) {
        if (values.isEmpty()) {
            return 0;
        }
        double sum = 0;
        for (int v : values) {
            sum += v;
        }
        return sum / values.size();
    }

    private static double variance(List<Integer> values, double avg) {
        if (values.isEmpty()) {
            return 0;
        }
        double sum = 0;
        for (int v : values) {
            sum += (v - avg) * (v - avg);
        }
        return sum / values.size();
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
