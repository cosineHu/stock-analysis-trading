package com.cosine.stock.domain.strategy;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * 单标的策略窗口（票 M2-06）：按交易日升序、<b>仅含有效 bar</b>（TSP matrix 的
 * valid-bar 语义——停牌缺失日不存在行，shift/滚动窗口按有效观测推进而非日历行）。
 * 评估点恒为最后一根 bar（{@code barsAgo=0}）。
 *
 * <p>缺失语义 fail-closed 对齐 numpy NaN 比较口径：越界/指标为 null 的取值一律
 * 返回 {@link Double#NaN}，Java 浮点比较对 NaN 恒为 false → 条件不成立，与
 * TSP 「NaN 参与比较 → entry 该项为假」逐条等价（{@code barsAgo} 越界即
 * valid_shift 的 NaN 头部）。窗口不可变；滑窗评估用 {@link List#subList(int, int)}
 * 前缀视图。
 *
 * @param symbol 标的（thscode 规范形）
 * @param name   标的名称（ST 风险警示判定来源；未知 → null）
 * @param bars   有效 bar 序列（升序、无空洞）
 */
public record StrategyWindow(String symbol, String name, List<StrategyBar> bars) {

    public StrategyWindow {
        Objects.requireNonNull(symbol, "symbol");
        bars = List.copyOf(bars);
    }

    /** 便捷构造（name 未知）。 */
    public static StrategyWindow of(String symbol, List<StrategyBar> bars) {
        return new StrategyWindow(symbol, null, bars);
    }

    /** 有效 bar 数。 */
    public int size() {
        return bars.size();
    }

    /** 是否存在 barsAgo 根之前的有效 bar（0 = 当日）。 */
    public boolean has(int barsAgo) {
        return barsAgo >= 0 && barsAgo < bars.size();
    }

    /** barsAgo 根之前的 bar（越界 → null）。 */
    public StrategyBar bar(int barsAgo) {
        int idx = bars.size() - 1 - barsAgo;
        return idx >= 0 ? bars.get(idx) : null;
    }

    /** 最新 bar（窗口非空前提，空窗口调用方先判 {@link #isEmpty()}）。 */
    public StrategyBar latest() {
        return bars.getLast();
    }

    public boolean isEmpty() {
        return bars.isEmpty();
    }

    // ---- NaN-coalescing 取值（fail-closed，见类注释）----
    // 数值取值一律经 F32.cast（TSP matrix 面板列全为 float32，条件在 float32
    // 上评估——取值侧取整后，窗口内两两比较与 Python 逐位一致）。

    public double open(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b == null ? Double.NaN : F32.cast(b.open());
    }

    public double high(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b == null ? Double.NaN : F32.cast(b.high());
    }

    public double low(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b == null ? Double.NaN : F32.cast(b.low());
    }

    public double close(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b == null ? Double.NaN : F32.cast(b.close());
    }

    public double volume(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b == null || b.volume() == null ? Double.NaN : F32.cast(b.volume());
    }

    public double amount(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b == null || b.amount() == null ? Double.NaN : F32.cast(b.amount());
    }

    public double turnoverRate(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b == null || b.turnoverRate() == null ? Double.NaN : F32.cast(b.turnoverRate());
    }

    /** barsAgo 前的连板计数（越界 → -1，不参与 ≥ 阈值比较）。 */
    public long consecutiveLimitUps(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b == null ? -1 : b.consecutiveLimitUps();
    }

    /** barsAgo 前的涨停锁板布尔（越界 → false）。 */
    public boolean limitUpLocked(int barsAgo) {
        StrategyBar b = bar(barsAgo);
        return b != null && b.limitUpLocked();
    }

    public double ma5(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::ma5);
    }

    public double ma10(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::ma10);
    }

    public double ma20(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::ma20);
    }

    public double ma30(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::ma30);
    }

    public double ma60(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::ma60);
    }

    public double volRatio5d(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::volRatio5d);
    }

    public double changePct(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::changePct);
    }

    public double macdDif(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::macdDif);
    }

    public double macdDea(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::macdDea);
    }

    /**
     * 预计算 RSI（oscillator 族实际窗口 6/14/24，TSP 无 rsi_12 列）。
     * 其它周期 fail-closed 抛出（TSP matrix 可即时计算任意 rsi_N；本侧只承接
     * 指标族产出窗口，参数越界属显式契约违背）。
     */
    public double rsi(int period, int barsAgo) {
        StrategyBar b = bar(barsAgo);
        if (b == null) {
            return Double.NaN;
        }
        Double v = switch (period) {
            case 6 -> b.rsi6();
            case 14 -> b.rsi14();
            case 24 -> b.rsi24();
            default -> throw new IllegalArgumentException(
                    "unsupported rsi period (precomputed: 6/14/24): " + period);
        };
        return v == null ? Double.NaN : F32.cast(v);
    }

    public double bollUpper(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::bollUpper);
    }

    public double bollLower(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::bollLower);
    }

    public double kdjK(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::kdjK);
    }

    public double kdjD(int barsAgo) {
        return orNan(bar(barsAgo), StrategyBar::kdjD);
    }

    private static double orNan(StrategyBar bar, Function<StrategyBar, Double> getter) {
        if (bar == null) {
            return Double.NaN;
        }
        Double v = getter.apply(bar);
        return v == null ? Double.NaN : F32.cast(v);
    }
}
