package com.cosine.stock.domain.factor;

/**
 * 因子表达式求值计划（票 M4-05，dsl.py Polars Expr 的 Java 对应物）。
 *
 * <p>纯函数：面板 → 全长 double[]（行序 = 面板行序）。求值语义对齐 dsl.py
 * 编译产出的 Polars Expr：
 * <ul>
 *   <li>NaN ≡ null（缺值不补零）；</li>
 *   <li>时序算子已在表达式内部按 symbol 段滚动（dsl.py 的 over("symbol")
 *       由 {@link FactorMatrix} 段索引表达）；截面算子按 date 分组
 *       （over("date")）；两阶段临时列物化在 Java 显式求值下天然成立，
 *       无需显式临时列；</li>
 *   <li><b>返回 null = E013 fail-closed</b>：依赖列在面板上缺失（dsl.py
 *       frame_transform 缺列返回 None 同语义），调用方转结构化错误。</li>
 * </ul>
 */
@FunctionalInterface
public interface FactorExpression {

    /** 求值；返回 null 表示依赖列缺失（E013）。返回数组为新建副本，调用方可持有。 */
    double[] eval(FactorMatrix matrix);
}
