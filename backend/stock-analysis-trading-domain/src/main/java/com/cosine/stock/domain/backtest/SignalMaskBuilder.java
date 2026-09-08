package com.cosine.stock.domain.backtest;

import java.util.List;
import java.util.Map;

/**
 * 信号掩码合并（移植 TSP strategy.py {@code StrategyBacktestService._build_signal_mask}）。
 *
 * <p>列名解析规则（TSP 同款）：信号名以 {@code signal_} 或 {@code csg_} 开头则直接作列名，
 * 否则补 {@code signal_} 前缀（{@code csg_} 为用户自定义策略信号命名空间，本仓 builtin
 * 信号统一落 {@code signal_{strategy_id}}）；面板上不存在的列跳过（不报错）。
 * 合并语义 = 逐列 OR；信号列表为空或全部缺席 → 全 false 掩码（TSP 空 masks 分支）。
 *
 * <p>纯函数：输入命名布尔列（长度 = 面板行数）+ 信号名列表，输出新数组，不改写输入。
 */
public final class SignalMaskBuilder {

    private SignalMaskBuilder() {
    }

    /** 信号名 → 面板列名（{@code signal_}/{@code csg_} 前缀直用，否则补 {@code signal_}）。 */
    public static String resolveColumnName(String signal) {
        return signal.startsWith("signal_") || signal.startsWith("csg_")
                ? signal : "signal_" + signal;
    }

    /**
     * 逐列 OR 合并。
     *
     * @param columns  面板信号列（键 = 列名；列长度必须等于 rowCount）
     * @param signals  信号名列表（TSP strategy entry_signals/exit_signals）
     * @param rowCount 面板行数
     * @return 合并后掩码（新数组；无命中列时为全 false）
     */
    public static boolean[] merge(Map<String, boolean[]> columns, List<String> signals,
                                  int rowCount) {
        boolean[] combined = new boolean[rowCount];
        for (String signal : signals) {
            boolean[] column = columns.get(resolveColumnName(signal));
            if (column == null) {
                continue;
            }
            if (column.length != rowCount) {
                throw new IllegalArgumentException("signal column " + signal + " length "
                        + column.length + " != panel rows " + rowCount);
            }
            for (int i = 0; i < rowCount; i++) {
                combined[i] |= column[i];
            }
        }
        return combined;
    }
}
