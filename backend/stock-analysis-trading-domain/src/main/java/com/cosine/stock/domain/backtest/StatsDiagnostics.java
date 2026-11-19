package com.cosine.stock.domain.backtest;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.cosine.stock.domain.backtest.SimStats.DrawdownSegment;
import com.cosine.stock.domain.backtest.SimStats.ExitReasonStat;
import com.cosine.stock.domain.backtest.SimStats.PeriodReturn;

/**
 * 交易细分诊断（M16-P1，VT 吸收件2）：从已产出的 trades / 逐日净值曲线上
 * 追加四项分解统计——纯装配层计算，零引擎撮合改动。全部基于
 * {@code NumericCompat.pyRound} 口径取整（ rates/均值 4 位、金额 2 位）。
 *
 * <p><b>口径声明</b>：periodReturns / drawdownSegments 的输入是两条路径各自的
 * 「逐日曲线」——portfolio 为账户净值（EquityPoint.value），independent 为
 * 候选执行样本收益曲线（退出日聚合，非账户净值、有交易日缺口）。同函数
 * 两种语义，mode 键由 stats 自带，消费侧自行区分（诚实呈现不修饰）。
 */
public final class StatsDiagnostics {

    private StatsDiagnostics() {
    }

    /**
     * 按退出原因分解：笔数 / 胜率（pnl_pct&gt;0）/ 累计盈亏额 / 平均收益率。
     * 笔数降序（同数按理由名字典序）；无成交返回空表。
     */
    public static List<ExitReasonStat> exitReasonStats(List<TradeRecord> trades) {
        if (trades == null || trades.isEmpty()) {
            return List.of();
        }
        Map<String, List<TradeRecord>> byReason = new TreeMap<>();
        for (TradeRecord trade : trades) {
            byReason.computeIfAbsent(trade.exitReason(), k -> new ArrayList<>()).add(trade);
        }
        List<ExitReasonStat> out = new ArrayList<>();
        for (Map.Entry<String, List<TradeRecord>> entry : byReason.entrySet()) {
            List<TradeRecord> group = entry.getValue();
            long wins = group.stream().filter(t -> t.pnlPct() > 0).count();
            double totalAmount = group.stream().mapToDouble(TradeRecord::pnlAmount).sum();
            double avgPct = group.stream().mapToDouble(TradeRecord::pnlPct).average().orElse(0.0);
            out.add(new ExitReasonStat(entry.getKey(), group.size(),
                    NumericCompat.pyRound(wins / (double) group.size(), 4),
                    NumericCompat.pyRound(totalAmount, 2),
                    NumericCompat.pyRound(avgPct, 4)));
        }
        out.sort((a, b) -> b.count() != a.count()
                ? Long.compare(b.count(), a.count())
                : a.reason().compareTo(b.reason()));
        return List.copyOf(out);
    }

    /**
     * 最大连亏笔数：按退出日时序（同日保持落账序）扫描，pnl_pct &lt; 0 记亏损
     * （=0 不计——零盈亏非亏损）；无成交返回 0。
     */
    public static long maxConsecutiveLoss(List<TradeRecord> trades) {
        if (trades == null || trades.isEmpty()) {
            return 0L;
        }
        List<TradeRecord> sorted = new ArrayList<>(trades);
        sorted.sort((a, b) -> a.exitDate().compareTo(b.exitDate()));
        long max = 0;
        long cur = 0;
        for (TradeRecord trade : sorted) {
            if (trade.pnlPct() < 0) {
                cur++;
                max = Math.max(max, cur);
            } else {
                cur = 0;
            }
        }
        return max;
    }

    /**
     * 分周期（月度）收益表：逐日净值按日差分（v_i/v_{i-1}−1）归属到 v_i 所在月
     * 复利链乘；首点无前日、不计收益。无数据的月份不出行（如实，不补零）。
     */
    public static List<PeriodReturn> periodReturns(List<SimResult.EquityPoint> curve) {
        if (curve == null || curve.size() < 2) {
            return List.of();
        }
        Map<String, Double> byMonth = new LinkedHashMap<>();
        for (int i = 1; i < curve.size(); i++) {
            double prev = curve.get(i - 1).value();
            double cur = curve.get(i).value();
            if (!(prev > 0) || !(cur > 0)) {
                continue;   // 非正净值（防御）不计收益率
            }
            String month = curve.get(i).date().substring(0, 7);
            double daily = cur / prev - 1.0;
            byMonth.merge(month, daily, (a, b) -> (1 + a) * (1 + b) - 1);
        }
        List<PeriodReturn> out = new ArrayList<>();
        for (Map.Entry<String, Double> entry : byMonth.entrySet()) {
            out.add(new PeriodReturn(entry.getKey(),
                    NumericCompat.pyRound(entry.getValue(), 4)));
        }
        return List.copyOf(out);
    }

    /**
     * 回撤区间列表：逐日净值扫峰谷——净值创新高开新峰，低于峰即回撤（追踪谷底），
     * 恢复到峰值价闭段（recovery=恢复日）；曲线终止仍未恢复 → recovery=null（如实）。
     * 深度 0 的段不产出。峰值/谷底取<b>值</b>口径（同 max_drawdown）。
     */
    public static List<DrawdownSegment> drawdownSegments(List<SimResult.EquityPoint> curve) {
        if (curve == null || curve.isEmpty()) {
            return List.of();
        }
        List<DrawdownSegment> out = new ArrayList<>();
        double peakValue = Double.NEGATIVE_INFINITY;
        String peakDate = null;
        double troughValue = Double.POSITIVE_INFINITY;
        String troughDate = null;
        boolean inDd = false;
        for (SimResult.EquityPoint point : curve) {
            double v = point.value();
            if (!inDd && v >= peakValue) {
                peakValue = v;
                peakDate = point.date();
            } else if (v < peakValue) {
                if (!inDd || v < troughValue) {
                    troughValue = v;
                    troughDate = point.date();
                }
                inDd = true;
            }
            if (inDd && v >= peakValue) {
                out.add(new DrawdownSegment(peakDate, troughDate, point.date(),
                        NumericCompat.pyRound(troughValue / peakValue - 1.0, 4)));
                inDd = false;
                peakValue = v;
                peakDate = point.date();
                troughValue = Double.POSITIVE_INFINITY;
                troughDate = null;
            }
        }
        if (inDd && troughDate != null) {
            out.add(new DrawdownSegment(peakDate, troughDate, null,
                    NumericCompat.pyRound(troughValue / peakValue - 1.0, 4)));
        }
        return List.copyOf(out);
    }
}
