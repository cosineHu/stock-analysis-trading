package com.cosine.stock.domain.strategy;

/**
 * float32 语义镜像（票 M2-06）：TSP matrix 将全部面板列 cast 为 float32，
 * compute_signals 的条件比较/算术均在 float32 上进行（numpy NEP-50：python
 * 标量弱提升为 float32）。本侧窗口取值已按 float32 取整，凡与参数阈值或派生
 * 算术发生浮点交互处，须经本类镜像（先 cast float 再运算/比较），否则
 * 「double 恰好越过阈值、float32 恰好并列」的边界（如 5% 涨停日涨幅
 * = 0.05+1ulp 对 min_change=5% 阈值）会与 vendored Python 信号不一致。
 *
 * <p>IEEE 754 单精度运算 Java float 与 numpy float32 逐位一致；float→double
 * 精确、比较单调，故「双侧 cast float 后按 double 比较」≡ float32 比较。
 */
public final class F32 {

    private F32() {
    }

    /** float32 取整（numpy 面板列 cast 语义）。 */
    public static double cast(double v) {
        return (double) (float) v;
    }

    /** a &gt; b（双侧 float32 后比较）。 */
    public static boolean gt(double a, double b) {
        return (float) a > (float) b;
    }

    /** a &ge; b（双侧 float32 后比较）。 */
    public static boolean ge(double a, double b) {
        return (float) a >= (float) b;
    }

    /** a &lt; b（双侧 float32 后比较）。 */
    public static boolean lt(double a, double b) {
        return (float) a < (float) b;
    }

    /** a &le; b（双侧 float32 后比较）。 */
    public static boolean le(double a, double b) {
        return (float) a <= (float) b;
    }

    /** a + b（float32 加法）。 */
    public static double add(double a, double b) {
        return (float) a + (float) b;
    }

    /** a − b（float32 减法）。 */
    public static double sub(double a, double b) {
        return (float) a - (float) b;
    }

    /** a × b（float32 乘法）。 */
    public static double mul(double a, double b) {
        return (float) a * (float) b;
    }

    /** a / b（float32 除法）。 */
    public static double div(double a, double b) {
        return (float) a / (float) b;
    }
}
