package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.market.PriceLimits;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 涨跌停锁标志现算（移植 TSP matrix.py {@code _limit_lock_matrices} 撮合消费面）。
 *
 * <p>口径（与 TSP 逐条对齐）：
 * <ul>
 *   <li><b>参考价（除权双序列，票 03 接线）</b>：同一标的<b>上一根有行情行</b>的收盘，
 *       常态取<b>未复权昨收</b>（previous_raw）；close/raw_close 复权比（current_adjustment
 *       = close/raw_close，raw 非有限或 0 → NaN）较上一有行情行跳变 &gt; 1e-6 时
 *       （adjustment_changed = 双端 finite 且 |Δ| &gt; 1e-6）切换为<b>前复权昨收 ÷ 当日
 *       复权比</b>（previous_close / safe_adjustment——还原到当日未复权口径 = 交易所
 *       除权参考价；safe_adjustment = 复权比 finite 且 &gt; 0 否则 1.0）——TSP matrix.py
 *       L2222-2237 逐行镜像。除权日参考价若仍取前复权昨收（旧口径）或未复权昨收，
 *       会分别漏检真封死跌停 / 产生虚假触跌停锁 → 引擎误挂 pending_exit；</li>
 *   <li><b>触板价</b>：当日 <b>未复权收盘</b>（current_raw）对涨跌停价判定——
 *       交易所触板口径；</li>
 *   <li><b>生效涨跌幅</b>：{@link PriceLimits#priceLimitPct}（主板 10% / 创业板+科创板
 *       20% / 北交所 30%；主板 ST 名称 {@link PriceLimits#isRiskWarningName} 在
 *       2026-07-06 前取 5% 历史口径；创业板 2020-08-24 前回溯 10%——上游
 *       pre_gem_pct / numpy_limit_pct_for_date 按日期选向量的标量等价形式）；</li>
 *   <li><b>涨跌停价</b>：{@link PriceLimits#limitPrice}（整数分半进位，与 TSP
 *       numpy_limit_price 同式）；</li>
 *   <li><b>触板判定</b>：raw ≥ 涨停价 − {@value #TOUCH_TOLERANCE}（或 ≤ 跌停价 +
 *       容差）——TSP {@code - 0.005} 容差，与 {@code LimitStreakCalculator} 同值；</li>
 *   <li><b>有效性</b>：reference finite 且 &gt; 0、current_raw finite 且 &gt; 0
 *       （TSP valid 向量同式）；首行无参考 → 无信号。</li>
 * </ul>
 *
 * <p><b>裁量（声明）</b>：输入须为<b>行级有效 bar 序列</b>（每行 = 面板现存行；
 * close/raw_close 双 NaN 行视作缺席——保留上一参考不推进，TSP 仅在 present 格推进
 * previous_*，本仓对「行存在但价格 NaN」取保守值并锁定于单测，避免 NaN 污染次日
 * 参考）。另：最后一行用 instruments 最新权威涨跌停价覆盖（latest_limits）与指数
 * 基准曲线同属数据面接线，本票不接线（TSP apply_latest_limits 缺省路径同为基础口径）。
 * 等价性由 testfix BacktestLimitLockEquivalenceTest 以 fixture 锁标志逐格锁定
 * （fixture 无除权 → 复权比恒定 → 参考价恒取未复权昨收，与单序列口径结果不变）。
 *
 * @param limitUp     逐行涨停锁标志（与输入行序对齐；访问器返回快照拷贝）
 * @param limitDown   逐行跌停锁标志（同上）
 */
public record LimitLockFlags(boolean[] limitUp, boolean[] limitDown) {

    /** 触板容差（元；TSP _limit_lock_matrices / pipeline 同值）。 */
    public static final double TOUCH_TOLERANCE = 0.005;

    /** 复权比跳变阈值（TSP matrix.py L2196 同值）。 */
    public static final double ADJUSTMENT_CHANGE_EPS = 1e-6;

    /** 数组快照（防御性拷贝——内部数组不得经访问器外泄可变引用）。 */
    @Override
    public boolean[] limitUp() {
        return limitUp.clone();
    }

    /** 数组快照（防御性拷贝，同 {@link #limitUp()}）。 */
    @Override
    public boolean[] limitDown() {
        return limitDown.clone();
    }

    /**
     * 单序列口径（票02 签名保留）：closes 同时充当前复权与未复权收盘——复权比恒 1、
     * 永不跳变 → 参考价恒取未复权昨收，与双序列口径在无除权输入下逐格等价。
     */
    public static LimitLockFlags compute(List<String> symbols, List<LocalDate> dates,
                                         double[] closes, List<String> names) {
        return compute(symbols, dates, closes, closes, names);
    }

    /**
     * 双序列现算（close 前复权 + raw_close 未复权；行序任意——按 symbol 分组、
     * 组内按 date 升序推进）。
     *
     * @param symbols 逐行标的（thscode 规范形）
     * @param dates   逐行交易日
     * @param closes  逐行<b>前复权</b>收盘（enriched close 列）
     * @param raws    逐行<b>未复权</b>收盘（enriched raw_close 列；触板判定价）
     * @param names   逐行标的名称（ST 风险警示判定来源；null 视为非 ST）
     */
    public static LimitLockFlags compute(List<String> symbols, List<LocalDate> dates,
                                         double[] closes, double[] raws, List<String> names) {
        int rowCount = symbols.size();
        if (dates.size() != rowCount || closes.length != rowCount
                || raws.length != rowCount || names.size() != rowCount) {
            throw new IllegalArgumentException("lock flag inputs must be row-aligned: "
                    + rowCount + " symbols, " + dates.size() + " dates, "
                    + closes.length + " closes, " + raws.length + " raws, "
                    + names.size() + " names");
        }
        boolean[] up = new boolean[rowCount];
        boolean[] down = new boolean[rowCount];

        // symbol → 组内行号（按 date 升序；同日重复行保持输入序，由矩阵构建期另行拒重）
        Map<String, List<Integer>> rowsBySymbol = new TreeMap<>();
        for (int row = 0; row < rowCount; row++) {
            rowsBySymbol.computeIfAbsent(symbols.get(row), k -> new ArrayList<>()).add(row);
        }
        for (List<Integer> rows : rowsBySymbol.values()) {
            rows.sort((a, b) -> dates.get(a).compareTo(dates.get(b)));
            Double prevClose = null;   // previous_close（前复权）
            Double prevRaw = null;     // previous_raw（未复权）
            Double prevAdjustment = null; // previous_adjustment = close/raw_close
            for (int row : rows) {
                double close = closes[row];
                double raw = raws[row];
                // current_adjustment = close/raw_close（raw 非有限或 0 → NaN；NaN close 传播）
                double adjustment = Double.isFinite(raw) && raw != 0.0 && Double.isFinite(close)
                        ? close / raw : Double.NaN;
                // present 判定（本仓保守口径）：双序列齐备才推进 previous_*（NaN/缺席行
                // 不占位不污染——TSP 仅在 present 格推进；行存在但价格 NaN 的场景见类注）
                boolean present = Double.isFinite(close) && Double.isFinite(raw);
                if (prevAdjustment != null && present) {
                    boolean adjustmentChanged = Double.isFinite(adjustment)
                            && Math.abs(adjustment - prevAdjustment) > ADJUSTMENT_CHANGE_EPS;
                    // 除权日（复权比跳变）参考价 = 前复权昨收 ÷ 当日复权比（还原到当日
                    // 未复权口径 = 交易所除权参考价），常态取未复权昨收。直接拿前复权
                    // 昨收当参考价会把限价压低 F(prev)/F(today) 倍——窗口后还有更晚
                    // 除权事件时，除权日被误标涨停锁死、真封死跌停漏检（TSP 修复口径）。
                    double safeAdjustment = Double.isFinite(adjustment) && adjustment > 0
                            ? adjustment : 1.0;
                    Double reference = adjustmentChanged ? prevClose / safeAdjustment : prevRaw;
                    if (reference != null && Double.isFinite(reference) && reference > 0 && raw > 0) {
                        double pct = PriceLimits.priceLimitPct(symbols.get(row), dates.get(row),
                                PriceLimits.isRiskWarningName(names.get(row)));
                        up[row] = raw >= PriceLimits.limitPrice(reference, pct, true) - TOUCH_TOLERANCE;
                        down[row] = raw <= PriceLimits.limitPrice(reference, pct, false) + TOUCH_TOLERANCE;
                    }
                }
                if (present) {
                    prevClose = close;
                    prevRaw = raw;
                    prevAdjustment = adjustment;
                }
            }
        }
        return new LimitLockFlags(up, down);
    }
}
