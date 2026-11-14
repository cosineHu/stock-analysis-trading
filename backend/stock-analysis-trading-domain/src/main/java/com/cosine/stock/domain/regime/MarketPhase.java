package com.cosine.stock.domain.regime;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 市场情绪周期阶段（上游 services/market_phase.py 纯函数段直移）：
 * 冰点/启动/主升/高潮/退潮/修复六相，与 {@link RegimeMath} 的五档 state 并存——
 * state 是综合情绪分（回测环境过滤在用），phase 基于「连板梯队」刻画情绪周期
 * 位置（高度/宽度/晋级率/梯队完整度），供市场环境页分析与主线识别。
 *
 * <p>阈值标定：2020-08~2026-08 全市场 1454 个交易日 p10/p60/p90 分位数（上游
 * 标定脚本一次性运行）；关键异常段（2024-09/10 rally→climax→ebb、2024-01/02
 * 微盘退潮）人工核过归属。规则判定优先级：高潮 &gt; 主升 &gt; 冰点 &gt; 退潮
 * &gt; 启动 &gt; 修复（兜底）——冰点优先于退潮：持续死寂的市场是「冰点」而非
 * 「自高位退潮」。
 *
 * <p>平滑与持续性：驱动量 EMA α≈1/3（约 5 日）平滑后逐日判定，阶段切换需连续
 * {@value #CONFIRM_DAYS} 日同标签才生效；大盘弱档否决——正面阶段（主升/高潮/
 * 启动）不允许出现在五档 state 为弱势/偏弱的日子（涨停梯队可能与大盘背离，
 * 该否决保证「主升」在大盘层面也成立）。
 */
public final class MarketPhase {

    public static final String PHASE_ICE = "ice";
    public static final String PHASE_IGNITE = "ignite";
    public static final String PHASE_RALLY = "rally";
    public static final String PHASE_CLIMAX = "climax";
    public static final String PHASE_EBB = "ebb";
    public static final String PHASE_REPAIR = "repair";

    /** 阶段 → 展示名。 */
    public static final Map<String, String> PHASE_LABELS = Map.of(
            PHASE_ICE, "冰点",
            PHASE_IGNITE, "启动",
            PHASE_RALLY, "主升",
            PHASE_CLIMAX, "高潮",
            PHASE_EBB, "退潮",
            PHASE_REPAIR, "修复");

    // ── 阈值（上游标定常量，调整只需改这里） ──
    /** 高潮：情绪极端宣泄——二板以上宽度 ≥ p90 的 2 倍。 */
    public static final int CLIMAX_GE2 = 50;
    /** 高潮：首板数 ≥ p90 的 2.5 倍。 */
    public static final int CLIMAX_FIRST_BOARD = 220;
    /** 主升：高度/宽度/晋级率同时高于 p60。 */
    public static final int RALLY_HEIGHT = 7;
    public static final int RALLY_GE2 = 15;
    public static final double RALLY_PROMO = 0.23;
    /** 主升替代路：晋级率极强（p85+）+ 中等宽度/高度。 */
    public static final double RALLY_PROMO_ALT = 0.30;
    public static final int RALLY_GE2_ALT = 12;
    public static final int RALLY_HEIGHT_ALT = 5;
    /** 退潮：晋级率崩至 p20 以下且宽度自近期高位回落；或晋级/封板双弱。 */
    public static final double EBB_PROMO = 0.15;
    public static final double EBB_PROMO_STRICT = 0.13;
    public static final double EBB_SEAL = 0.57;
    public static final int EBB_RECENT_GE2 = 12;
    public static final int EBB_RECENT_HEIGHT = 6;
    /** 启动：宽度/高度自低位扩张且晋级率恢复。 */
    public static final int IGNITE_GE2_DELTA = 3;
    public static final int IGNITE_GE2 = 8;
    public static final double IGNITE_PROMO = 0.20;
    public static final int IGNITE_HEIGHT_DELTA = 1;
    public static final int IGNITE_HEIGHT = 5;
    public static final double IGNITE_PROMO_SOFT = 0.19;
    /** 冰点：高度/宽度/首板同时贴地（p10）。 */
    public static final int ICE_HEIGHT = 4;
    public static final int ICE_GE2 = 6;
    public static final int ICE_FIRST_BOARD = 24;
    /** 晋级率最小池（家数），低于此记 null（小样本噪声）。 */
    public static final int PROMO_MIN_POOL = 10;
    /** 阶段切换需连续同标签天数。 */
    public static final int CONFIRM_DAYS = 2;

    static final double EMA_ALPHA = 1.0 / 3.0;

    private MarketPhase() {
    }

    /** 单日梯队原始计数（聚合面产出）。 */
    public record LadderCounts(int firstBoard, int ge2Count, int ge3Count, int ge5Count,
                               int rungsFilled, int height, int promoPool, int promoOk) {
    }

    /** 梯队持久化字段（晋级率/梯队完整度整理后）。 */
    public record LadderRow(int firstBoard, int ge2Count, int ge3Count, int ge5Count,
                            double ladderCompleteness, int promoPool, Double promoRate) {
    }

    /**
     * 梯队原始值 → 持久化字段：完整度 = 非空档位数/(height−1)（height&lt;3 → 0）；
     * 晋级率 = ok/pool（池 &lt;{@value #PROMO_MIN_POOL} 家 → null 不造数）。
     */
    public static LadderRow finalizeLadder(LadderCounts c) {
        double completeness = c.height() >= 3
                ? (double) c.rungsFilled() / (c.height() - 1) : 0.0;
        Double promo = c.promoPool() >= PROMO_MIN_POOL
                ? Math.round(c.promoOk() / (double) c.promoPool() * 10000.0) / 10000.0 : null;
        return new LadderRow(c.firstBoard(), c.ge2Count(), c.ge3Count(), c.ge5Count(),
                Math.round(completeness * 10000.0) / 10000.0, c.promoPool(), promo);
    }

    /**
     * EMA 平滑（α 缺省 1/3）：None/NaN 前向沿用上一平滑值；序列开头缺失用首个
     * 有效值回填；全缺失 → 全 0（上游 _ema 同构）。
     */
    public static double[] ema(Double[] values) {
        return ema(values, EMA_ALPHA);
    }

    public static double[] ema(Double[] values, double alpha) {
        double[] out = new double[values.length];
        double cur = Double.NaN;
        for (int i = 0; i < values.length; i++) {
            Double v = values[i];
            if (v == null || v.isNaN()) {
                out[i] = cur;
                continue;
            }
            cur = Double.isNaN(cur) ? v : cur + alpha * (v - cur);
            out[i] = cur;
        }
        // 前向回填：序列开头缺失用首个有效值；全缺失 → 全 0
        int firstValid = -1;
        for (int i = 0; i < out.length; i++) {
            if (!Double.isNaN(out[i])) {
                firstValid = i;
                break;
            }
        }
        if (firstValid < 0) {
            Arrays.fill(out, 0.0);
        } else {
            for (int i = 0; i < firstValid; i++) {
                out[i] = out[firstValid];
            }
        }
        return out;
    }

    /**
     * 全日序阶段重标。输入为按日期升序的并列序列（长度一致）：
     * 五档 state（可空元素 = 未启用否决）、height/first_board/ge2/seal 平滑前
     * 原值、promo（可空）。返回逐日 phase 标签。
     *
     * <p>处理链：promo 前向填充 → 各驱动 EMA 平滑 → 逐日规则判定（按优先级）
     * → 大盘弱档否决 → 连续 {@value #CONFIRM_DAYS} 日同标签才切换。
     */
    public static String[] classifyPhaseSeries(List<String> states,
                                               double[] height,
                                               double[] firstBoard,
                                               double[] ge2,
                                               Double[] promoRate,
                                               double[] sealRate) {
        int n = height.length;
        double[] heightS = ema(box(height));
        double[] firstS = ema(box(firstBoard));
        double[] ge2S = ema(box(ge2));
        double[] promoS = ema(promoRate);
        double[] sealS = ema(box(sealRate));

        String current = null;
        String pending = null;
        int pendingRun = 0;
        String[] labels = new String[n];
        for (int i = 0; i < n; i++) {
            String raw = rawLabel(i, heightS, firstS, ge2S, promoS, sealS);
            // 大盘弱档否决：正面阶段不允许出现在弱势/偏弱日（state 缺失不启用）
            if (states != null && raw != null
                    && (raw.equals(PHASE_CLIMAX) || raw.equals(PHASE_RALLY)
                    || raw.equals(PHASE_IGNITE))) {
                String state = states.get(i);
                if ("weak".equals(state) || "lean_weak".equals(state)) {
                    raw = PHASE_REPAIR;
                }
            }
            if (current == null) {
                current = raw;
                labels[i] = current;
                continue;
            }
            if (raw.equals(current)) {
                labels[i] = current;
                pending = null;
                pendingRun = 0;
                continue;
            }
            if (raw.equals(pending)) {
                pendingRun++;
            } else {
                pending = raw;
                pendingRun = 1;
            }
            if (pendingRun >= CONFIRM_DAYS) {
                current = raw;
                labels[i] = current;
                pending = null;
                pendingRun = 0;
            } else {
                labels[i] = current;
            }
        }
        return labels;
    }

    /** 逐日规则判定（上游 raw_label 同构；ge2/height 的「5 日前」越界取首日）。 */
    private static String rawLabel(int i, double[] heightS, double[] firstS, double[] ge2S,
                                   double[] promoS, double[] sealS) {
        double h = heightS[i];
        double fb = firstS[i];
        double g2 = ge2S[i];
        double pr = promoS[i];
        double sr = sealS[i];
        double g2Prev = ge2S[Math.max(0, i - 5)];
        double hPrev = heightS[Math.max(0, i - 5)];
        // 高潮
        if (g2 >= CLIMAX_GE2 || fb >= CLIMAX_FIRST_BOARD) {
            return PHASE_CLIMAX;
        }
        // 主升
        if (h >= RALLY_HEIGHT && g2 >= RALLY_GE2 && pr >= RALLY_PROMO) {
            return PHASE_RALLY;
        }
        if (pr >= RALLY_PROMO_ALT && g2 >= RALLY_GE2_ALT && h >= RALLY_HEIGHT_ALT) {
            return PHASE_RALLY;
        }
        // 冰点（优先于退潮：持续死寂 ≠ 自高位退潮）
        if (h <= ICE_HEIGHT && g2 <= ICE_GE2 && fb <= ICE_FIRST_BOARD) {
            return PHASE_ICE;
        }
        // 退潮：自高位回落 + 晋级率坍塌；或晋级/封板双弱
        boolean fromHigh = g2Prev >= EBB_RECENT_GE2 || hPrev >= EBB_RECENT_HEIGHT;
        if (fromHigh && pr <= EBB_PROMO && g2 < g2Prev) {
            return PHASE_EBB;
        }
        if (pr <= EBB_PROMO_STRICT && sr <= EBB_SEAL) {
            return PHASE_EBB;
        }
        // 启动：自低位扩张
        if (g2 - g2Prev >= IGNITE_GE2_DELTA && g2 >= IGNITE_GE2 && pr >= IGNITE_PROMO) {
            return PHASE_IGNITE;
        }
        if (h - hPrev >= IGNITE_HEIGHT_DELTA && h >= IGNITE_HEIGHT && pr >= IGNITE_PROMO_SOFT) {
            return PHASE_IGNITE;
        }
        return PHASE_REPAIR;
    }

    public static String phaseLabel(String phase) {
        return PHASE_LABELS.getOrDefault(phase, phase);
    }

    private static Double[] box(double[] values) {
        Double[] out = new Double[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = values[i];
        }
        return out;
    }
}
