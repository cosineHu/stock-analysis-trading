package com.cosine.stock.domain.backtest;

/**
 * 分钟级成交回放的参考线计算（移植 TSP minute_trigger.py；
 * 买卖两侧同守「当日已知」纪律）。
 *
 * <p>参考线在当日开盘即必须已知：含当根收盘的均线会让盘中模拟成交价依赖
 * 15:00 才确定的收盘价（前视），污染 minute_fill 声称的分钟级精确成交。
 *
 * <p>入场侧参考线（前 window−1 根收盘均值）由 {@link MarketMatrixBuilder} 的
 * stripped-MA 参考列承担（{@code (window×maN − close)/(window−1)}，#388 口径）；
 * 本类只补<b>出场触发线</b>——{@code exit_fill=signal_next_minute} 时，可回放的
 * 卖出信号格用反解线覆写 stripped-MA 参考列（{@code build_market_matrix_from_signals}
 * 的 minute_exit_trigger 分支同语义）。
 */
public final class MinuteTriggerReference {

    /** 支持分钟触发回放的卖出信号（TSP MINUTE_EXIT_TRIGGER_SIGNALS）。 */
    public static final java.util.Set<String> MINUTE_EXIT_TRIGGER_SIGNALS = java.util.Set.of(
            "signal_ma5_breakdown",
            "signal_ma10_breakdown",
            "signal_ma20_breakdown",
            "signal_ma_dead_5_20");

    private MinuteTriggerReference() {
    }

    /**
     * 为可回放的卖出信号计算当日已知的价格触发线（{@code build_minute_exit_reference}）。
     *
     * <p>逐行计算：行上出场信号码命中触发信号集时，按当日均线反解「使均线与收盘
     * 相交的价格」；结果须有限正值，否则留 NaN（调用方按无参考线退化 VWAP）。
     *
     * @param close         当根收盘列（长表行序）
     * @param ma5/ma10/ma20 enriched 均线列（含当根收盘；缺列传 null）
     * @param exitSignalCode 行出场信号码（exit_signal_ids 下标；-1 = 无）
     * @param exitSignalIds  出场信号 id 表（矩阵注入序）
     * @return 与入参等长的参考线（无触发行 = NaN）
     */
    public static double[] buildExitTriggerReference(double[] close, double[] ma5,
                                                     double[] ma10, double[] ma20,
                                                     int[] exitSignalCode,
                                                     String[] exitSignalIds) {
        double[] result = new double[close.length];
        java.util.Arrays.fill(result, Double.NaN);
        for (int row = 0; row < close.length; row++) {
            String signalId = exitSignalCode[row] >= 0
                    && exitSignalCode[row] < exitSignalIds.length
                    ? exitSignalIds[exitSignalCode[row]] : null;
            if (signalId == null || !MINUTE_EXIT_TRIGGER_SIGNALS.contains(signalId)) {
                continue;
            }
            double c = close[row];
            if (!Double.isFinite(c) || c <= 0) {
                continue;
            }
            Double value = switch (signalId) {
                case "signal_ma5_breakdown" -> ma5 != null
                        ? strip(ma5[row], c, 5, 4) : null;
                case "signal_ma10_breakdown" -> ma10 != null
                        ? strip(ma10[row], c, 10, 9) : null;
                case "signal_ma20_breakdown" -> ma20 != null
                        ? strip(ma20[row], c, 20, 19) : null;
                // ma5 死叉 ma20：解 x 使 ma5_new(x) == ma20_new(x)，即 (sum19 − 4·sum4)/3
                case "signal_ma_dead_5_20" -> ma5 != null && ma20 != null
                        ? deadCross(ma5[row], ma20[row], c) : null;
                default -> null;
            };
            if (value != null && Double.isFinite(value) && value > 0) {
                result[row] = value;
            }
        }
        return result;
    }

    /** 反解单均线触发线：x = (window×maN − close)/(window−1)。 */
    private static Double strip(double ma, double close, double window, double windowMinusOne) {
        if (!Double.isFinite(ma) || ma <= 0) {
            return null;
        }
        return (window * ma - close) / windowMinusOne;
    }

    /** ma5/ma20 双均线死叉触发线（TSP (sum19 − 4·sum4)/3 同式）。 */
    private static Double deadCross(double ma5, double ma20, double close) {
        if (!Double.isFinite(ma5) || ma5 <= 0 || !Double.isFinite(ma20) || ma20 <= 0) {
            return null;
        }
        double sum4 = 5.0 * ma5 - close;
        double sum19 = 20.0 * ma20 - close;
        return (sum19 - 4.0 * sum4) / 3.0;
    }
}
