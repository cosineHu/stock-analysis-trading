package com.cosine.stock.domain.monitor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 轮询放量（volume_delta）窗口差分领域纯函数（票 M3-06）——移植 TSP
 * services/quote_service.py {@code _update_volume_delta} 快照差分状态机 +
 * strategy/monitor.py {@code _evaluate_volume_delta} 阈值判定（port-trace 同票登记）。
 *
 * <p>TSP 语义为「相邻两次全市场快照差值」单轮口径；本票按工单契约为<b>窗口口径</b>：
 * 引擎从轮询快照的 volume 差分累积窗口序列（非分钟 K），窗口 = 规则
 * {@code window_minutes}（1/3/5/10/15 分钟）。差分状态机逐条镜像 TSP：
 *
 * <ul>
 *   <li>首轮无 prev → 不产差值（prev 更新）；</li>
 *   <li>跨日（sameDay=false）→ 重置：不产差值、prev 更新（TSP _prev_volume_date）；</li>
 *   <li>非连续竞价（午休/竞价窗口，continuousSession=false）→ 不产差值、prev
 *       持续更新（TSP test_delta_not_continuous_trading 语义）；</li>
 *   <li>开盘保护（prev 早于连续时段起点而 cur 已入时段）→ 该轮不产差值、prev
 *       更新（TSP test_delta_open_protection：9:29 的 prev → 9:31 本轮不触发）；</li>
 *   <li>cur.volume &lt; prev.volume（重置，如除权/数据修复）→ 差值丢弃、prev
 *       更新（TSP 同语义，绝不产负差值）；</li>
 *   <li>其余 → 差值 = cur − prev（volume 手口径恒参与；amount 需两侧均非 null）。</li>
 * </ul>
 *
 * <p>窗口和（{@link #windowDelta}）：单 tick 差值带时间戳入序列（引擎持有、按
 * 最大窗口 15 分钟 + 裕量修剪——<b>内存上界声明</b>：每标的 ≤ ⌈16min/轮询间隔⌉ 条
 * 差值记录，仅维护快照池标的）；窗口和 = 序列中 ts &gt; now − window 的差值求和，
 * 空序列（冷启动/窗口内无差分）→ null = 引擎跳过该标的评估（重启后序列冷启动
 * 首轮跳过语义，工单声明）。
 *
 * <p>方向语义（读 TSP 定）：TSP volume_delta 无 direction 字段——仅<b>放量</b>
 * （窗口增量 ≥ 阈值触发），无缩量触发面；规则 direction 字段不参与本类判定。
 */
public final class VolumeDeltaWindows {

    /** 支持的窗口分钟集（工单契约：1/3/5/10/15）。 */
    public static final List<Integer> WINDOW_MINUTES = List.of(1, 3, 5, 10, 15);

    /** 序列保留时长（毫秒）= 最大窗口 15 分钟 + 1 分钟采样裕量（内存上界依据）。 */
    public static final long SERIES_RETENTION_MS = 16L * 60_000L;

    private VolumeDeltaWindows() {
    }

    /** 轮询快照采样（volume 手口径；amount 可空——快照未披露不补零）。 */
    public record Sample(long tsMs, double volume, Double amount) {
    }

    /** 单 tick 差值（present=false = 本轮不产差值——状态机各重置分支）。 */
    public record TickDelta(Double volume, Double amount) {

        public static final TickDelta NONE = new TickDelta(null, null);

        public boolean present() {
            return volume != null;
        }
    }

    /** 带 tick 时间戳的差值（引擎序列元素，窗口求和输入）。 */
    public record TimedDelta(long tsMs, double volume, Double amount) {
    }

    /**
     * 差分状态机单步：prev = 上一采样（null = 首轮/重置后），cur = 本轮采样。
     * 守卫位由调用方编排（引擎持有时钟/时段语义）：sameDay、continuousSession、
     * crossedSessionStart = prev 早于连续时段起点且 cur 已入时段。prev 更新责任在
     * 调用方（恒以 cur 为新 prev——与 TSP「prev 持续更新」一致）。
     */
    public static TickDelta onTick(Sample prev, Sample cur, boolean sameDay,
                                   boolean continuousSession, boolean crossedSessionStart) {
        if (prev == null || cur == null || !sameDay || !continuousSession
                || crossedSessionStart) {
            return TickDelta.NONE;
        }
        if (!Double.isFinite(prev.volume()) || !Double.isFinite(cur.volume())) {
            return TickDelta.NONE;   // 量不可用（未披露）不臆造差值
        }
        if (cur.volume() < prev.volume()) {
            return TickDelta.NONE;   // 重置丢弃（除权/修复），prev 照常更新
        }
        double dv = cur.volume() - prev.volume();
        Double da = prev.amount() != null && cur.amount() != null
                ? cur.amount() - prev.amount() : null;
        return new TickDelta(dv, da);
    }

    /**
     * 窗口差值：deltas 序列中 ts &gt; now − windowMinutes 的差值求和（volume 恒、
     * amount 全序列可求和才出）；空窗 → null（冷启动跳过语义）。
     */
    public static TickDelta windowDelta(List<TimedDelta> deltas, long nowMs, int windowMinutes) {
        if (deltas == null || deltas.isEmpty() || windowMinutes <= 0) {
            return TickDelta.NONE;
        }
        long cutoff = nowMs - windowMinutes * 60_000L;
        double dv = 0;
        double da = 0;
        boolean amountComplete = true;
        int count = 0;
        for (TimedDelta d : deltas) {
            if (d.tsMs() <= cutoff) {
                continue;
            }
            dv += d.volume();
            if (d.amount() != null) {
                da += d.amount();
            } else {
                amountComplete = false;
            }
            count++;
        }
        if (count == 0) {
            return TickDelta.NONE;
        }
        return new TickDelta(dv, amountComplete ? da : null);
    }

    /**
     * 序列修剪（引擎每 tick 调用）：仅保留 ts &gt; now − {@link #SERIES_RETENTION_MS}
     * 的差值（内存上界依据；返回新列表、入参不变——纯函数）。
     */
    public static List<TimedDelta> retain(List<TimedDelta> deltas, long nowMs) {
        if (deltas == null || deltas.isEmpty()) {
            return List.of();
        }
        long cutoff = nowMs - SERIES_RETENTION_MS;
        List<TimedDelta> out = new ArrayList<>(deltas.size());
        for (TimedDelta d : deltas) {
            if (d.tsMs() > cutoff) {
                out.add(d);
            }
        }
        return out;
    }

    /**
     * 基础粗过滤（TSP _volume_delta_basic_mask 行级语义镜像）：过滤项缺值/不可用 →
     * 该标的被滤出（polars null 比较恒 false 同构，不补零放行）；
     * <b>market_cap_min/float_cap_min/float_cap_max 需股本源（SnapshotQuote 无
     * total_shares/float_shares）→ 本仓该项整体不可评估，按 TSP「字段缺失时该项
     * 跳过」语义略过该过滤项（引擎 debug 留痕一次，不冒充通过也不全量滤出——
     * 默认 basic_filter 含 market_cap_min=10e8，若按缺源滤出全标的则 volume_delta
     * 永不触发，与票意相悖，声明）</b>。可评估面 = price_min/max（快照 last_price）、
     * amount_min（快照 amount）、exclude_st（快照 name）。
     *
     * @return true = 通过粗过滤（可参与阈值比较）
     */
    public static boolean passesBasicFilter(Double lastPrice, Double amount, String name,
                                            Map<String, Object> filter) {
        if (filter == null || filter.isEmpty()) {
            return true;
        }
        Double priceMin = positiveNumber(filter.get("price_min"));
        Double priceMax = positiveNumber(filter.get("price_max"));
        Double amountMin = positiveNumber(filter.get("amount_min"));
        Object excludeSt = filter.get("exclude_st");
        if (priceMin != null && (lastPrice == null || lastPrice < priceMin)) {
            return false;
        }
        if (priceMax != null && (lastPrice == null || lastPrice > priceMax)) {
            return false;
        }
        if (amountMin != null && (amount == null || amount < amountMin)) {
            return false;
        }
        if (Boolean.TRUE.equals(excludeSt) && name != null
                && name.toUpperCase().contains("ST")) {
            return false;
        }
        return true;
    }

    /** 过滤值解析：正数字有效（null = 未配置该项跳过）；非正/非法按未配置（保存面已 fail-closed，防御性兜底）。 */
    private static Double positiveNumber(Object raw) {
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            return Double.isFinite(v) && v > 0 ? v : null;
        }
        return null;
    }
}
