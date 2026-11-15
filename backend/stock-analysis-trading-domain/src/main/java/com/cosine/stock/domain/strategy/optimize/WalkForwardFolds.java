package com.cosine.stock.domain.strategy.optimize;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 滚动样本外检验数学核（§四十三，上游 walkforward.py 纯数学段逐语义移植）：
 * 滚动 fold 切分（训练窗固定长度、测试窗紧接训练末日<b>次日</b>起——闭区间回测
 * 的前视泄漏隔断）、OOS 聚合（折间复利 / 归一空间 IS-OOS 退化 / 一致性）。
 * 无效折（无 best_params / OOS 出错 / OOS 交易数不达标）进 skipped 不混入聚合
 * ——无效折伪装成 0 收益曾是上游 H1/H2 的根因。
 */
public final class WalkForwardFolds {

    private WalkForwardFolds() {
    }

    public record Fold(int index, LocalDate trainStart, LocalDate trainEnd,
                       LocalDate testStart, LocalDate testEnd) {
    }

    /**
     * 滚动窗口 fold 切分：测试区间超出 end 即停；数据区间放不下一折则抛。
     * {@code trainDays/testDays/stepDays} 全为自然日（上游 timedelta 语义）。
     */
    public static List<Fold> generateFolds(LocalDate start, LocalDate end,
                                           int trainDays, int testDays, int stepDays) {
        if (trainDays <= 0 || testDays <= 0 || stepDays <= 0) {
            throw new IllegalArgumentException("train_days / test_days / step_days 必须为正");
        }
        List<Fold> folds = new ArrayList<>();
        int i = 0;
        LocalDate trainStart = start;
        while (true) {
            LocalDate trainEnd = trainStart.plusDays(trainDays);
            // 测试区间从训练末日的次日开始：闭区间下 test_start==train_end 会让该日
            // K 线同时进训练优化与 OOS 首日，构成前视泄漏。后移一天隔断。
            LocalDate testStart = trainEnd.plusDays(1);
            LocalDate testEnd = testStart.plusDays(testDays);
            if (testEnd.isAfter(end)) {
                break;
            }
            folds.add(new Fold(i, trainStart, trainEnd, testStart, testEnd));
            i++;
            trainStart = trainStart.plusDays(stepDays);
        }
        if (folds.isEmpty()) {
            throw new IllegalArgumentException(
                    "数据区间不足以切出至少一折 (需 train+test=" + (trainDays + testDays)
                            + "天, 实有 " + (end.toEpochDay() - start.toEpochDay()) + "天)");
        }
        return folds;
    }

    /**
     * 从<b>有效折</b>聚合（上游 aggregate_oos）：复利净值 / IS-OOS 退化 / 一致性。
     * 每折取值经取值缝（编排层从折记录提取 index/test_end/oos total_return/
     * is_score/oos_objective）。
     *
     * <ul>
     *   <li>compounded_oos_return：各折 OOS 总收益复利；</li>
     *   <li>degradation：归一空间 IS 均值 − OOS 均值，正值 = 样本外退化（过拟合
     *       信号），min 类目标取负后方向同样正确；</li>
     *   <li>consistency：OOS 总收益 &gt; 0 的折占比（与目标方向无关）。</li>
     * </ul>
     */
    public static Map<String, Object> aggregateOos(
            List<Map<String, Object>> validFoldRecords, String direction,
            Function<Map<String, Object>, Integer> indexOf,
            Function<Map<String, Object>, LocalDate> testEndOf,
            Function<Map<String, Object>, Double> oosTotalReturnOf,
            Function<Map<String, Object>, Double> isScoreOf,
            Function<Map<String, Object>, Double> oosObjectiveOf) {
        int n = validFoldRecords.size();
        Map<String, Object> out = new LinkedHashMap<>();
        if (n == 0) {
            out.put("n_folds", 0);
            out.put("compounded_oos_return", 0.0);
            out.put("avg_is_objective", null);
            out.put("avg_oos_objective", null);
            out.put("degradation", null);
            out.put("consistency", 0.0);
            out.put("oos_equity_curve", List.of());
            return out;
        }
        double equity = 1.0;
        List<Map<String, Object>> curve = new ArrayList<>();
        int nPositive = 0;
        for (Map<String, Object> f : validFoldRecords) {
            Double r = oosTotalReturnOf.apply(f);
            double rv = r == null ? 0.0 : r;
            equity *= (1 + rv);
            if (rv > 0) {
                nPositive++;
            }
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("fold", indexOf.apply(f));
            point.put("date", testEndOf.apply(f).toString());
            point.put("value", Math.round(equity * 1.0e4) / 1.0e4);
            curve.add(point);
        }
        List<Double> isVals = new ArrayList<>();
        List<Double> oosVals = new ArrayList<>();
        for (Map<String, Object> f : validFoldRecords) {
            Double is = isScoreOf.apply(f);
            if (is != null) {
                isVals.add(is);
            }
            Double oos = oosObjectiveOf.apply(f);
            if (oos != null) {
                oosVals.add(oos);
            }
        }
        Double avgIs = isVals.isEmpty() ? null
                : round4(isVals.stream().mapToDouble(Double::doubleValue).sum() / isVals.size());
        Double avgOos = oosVals.isEmpty() ? null
                : round4(oosVals.stream().mapToDouble(Double::doubleValue).sum() / oosVals.size());
        Double degradation = avgIs != null && avgOos != null
                ? round4(norm(avgIs, direction) - norm(avgOos, direction)) : null;
        out.put("n_folds", n);
        out.put("compounded_oos_return", round4(equity - 1.0));
        out.put("avg_is_objective", avgIs);
        out.put("avg_oos_objective", avgOos);
        out.put("degradation", degradation);
        out.put("consistency", round4((double) nPositive / n));
        out.put("oos_equity_curve", curve);
        return out;
    }

    private static double norm(double v, String direction) {
        return "min".equals(direction) ? -v : v;
    }

    private static double round4(double v) {
        return Math.round(v * 1.0e4) / 1.0e4;
    }
}
