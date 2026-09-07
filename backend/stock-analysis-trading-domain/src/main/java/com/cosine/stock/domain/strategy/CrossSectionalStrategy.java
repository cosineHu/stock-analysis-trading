package com.cosine.stock.domain.strategy;

import java.util.List;

/**
 * 截面策略契约（票 M2-06）：信号依赖同一交易日的全市场截面（如截面排名/归一化
 * 评分），无法分解为单标的纯函数——TSP matrix_native 的截面型策略
 * （factor_rank_research：min-max 归一化加权评分 + top_rank 截断）实现本接口。
 *
 * <p>窗口须<b>按 symbol 升序</b>且对齐同一评估日（各窗口最后一根 bar 同日）：
 * symbol 序即 TSP 矩阵资产轴序（unique().sort()），top_rank 并列时按该序稳定截断。
 * 返回与入参同序的信号列表。
 */
public interface CrossSectionalStrategy {

    /**
     * 在各窗口最后一根 bar 对齐的交易日上做截面评估。
     *
     * @param windows 按 symbol 升序、末日对齐的单标的窗口
     * @param params  schema 校验后的参数
     * @return 与 windows 同序的信号
     */
    List<StrategySignal> evaluateCrossSection(List<StrategyWindow> windows, StrategyParams params);
}
