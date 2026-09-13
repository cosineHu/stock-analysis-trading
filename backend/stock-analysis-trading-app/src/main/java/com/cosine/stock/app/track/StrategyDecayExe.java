package com.cosine.stock.app.track;

import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.track.TrackRepository;
import com.cosine.stock.infrastructure.storage.track.TrackRepository.SignalRow;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 策略信号健康度监测（吸收改进项 08， Decay 状态机工程化——吸收清单描述的
 * 三阈值四态 + 连续降级链；上游 decay.py 源已不在本地克隆，按清单语义实现）：
 *
 * <p>对策略观察（track）注册的每条 BUY/SELL 信号做事后对账——信号日 +3 交易日
 * 前向收益（enriched 前复权收口径）：BUY hit = ret &gt; 0、SELL hit = ret &lt; 0；
 * 滚动窗口（最近 {@value #WINDOW} 条已到期信号）命中率映射四态：
 * <ul>
 *   <li>HEALTHY ≥ {@value #HEALTHY_THRESHOLD}（建议 active 继续采信）；</li>
 *   <li>WARNING ≥ {@value #WARNING_THRESHOLD}（建议 monitoring 加强观察）；</li>
 *   <li>DECAYED ≥ {@value #DECAYED_THRESHOLD}（建议 decayed 暂停采信）；</li>
 *   <li>CRITICAL 低于该档（建议 disabled 停用）；</li>
 *   <li>样本 &lt; {@value #MIN_SAMPLE} → UNKNOWN（样本不足不判定，不臆造健康度）。</li>
 * </ul>
 * 未来窗口未到期的信号跳过不计（与决策信号归因同一诚实口径）。
 */
@Component
public class StrategyDecayExe {

    /** 滚动评估窗口（最近 N 条已到期信号）。 */
    static final int WINDOW = 30;
    /** 前向对账视野（交易日）。 */
    static final int HORIZON = 3;
    /** 判定最小样本。 */
    static final int MIN_SAMPLE = 5;
    static final double HEALTHY_THRESHOLD = 0.55;
    static final double WARNING_THRESHOLD = 0.45;
    static final double DECAYED_THRESHOLD = 0.35;

    private final TrackRepository track;
    private final ParquetEnrichedRepository enriched;

    public StrategyDecayExe(TrackRepository track, ParquetEnrichedRepository enriched) {
        this.track = track;
        this.enriched = enriched;
    }

    /** 单注册健康度投影（注册不存在/非本人 → null，控制器归 404）。 */
    public Map<String, Object> health(long userId, long registrationId) {
        if (track.find(userId, registrationId).isEmpty()) {
            return null;
        }
        return healthOf(registrationId, track.signals(registrationId, null, null, 500));
    }

    /** 当前用户全部注册的健康度概览（策略观察列表徽章面）。 */
    public List<Map<String, Object>> overview(long userId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var reg : track.list(userId)) {
            out.add(healthOf(reg.id(), track.signals(reg.id(), null, null, 500)));
        }
        return out;
    }

    private Map<String, Object> healthOf(long registrationId, List<SignalRow> signals) {
        // signals 倒序（最新在前）→ 滚动窗口取最新 WINDOW 条已到期信号
        LocalDate horizonFloor = horizonFloor();
        int hits = 0;
        int evaluated = 0;
        List<Integer> recentRets = new ArrayList<>();
        for (SignalRow signal : signals) {
            if (evaluated >= WINDOW) {
                break;
            }
            Double ret3 = forwardReturn(signal);
            if (ret3 == null) {
                continue;   // 视野未到期或该标的停牌：不计入
            }
            boolean hit = "BUY".equals(signal.direction()) ? ret3 > 0 : ret3 < 0;
            if (hit) {
                hits++;
            }
            evaluated++;
            recentRets.add((int) Math.round(ret3));
        }

        String state;
        String recommendedAction;
        if (evaluated < MIN_SAMPLE) {
            state = "unknown";
            recommendedAction = "active";
        } else {
            double rate = (double) hits / evaluated;
            if (rate >= HEALTHY_THRESHOLD) {
                state = "healthy";
                recommendedAction = "active";
            } else if (rate >= WARNING_THRESHOLD) {
                state = "warning";
                recommendedAction = "monitoring";
            } else if (rate >= DECAYED_THRESHOLD) {
                state = "decayed";
                recommendedAction = "paused";
            } else {
                state = "critical";
                recommendedAction = "disabled";
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("registration_id", registrationId);
        out.put("signals_total", signals.size());
        out.put("evaluated", evaluated);
        out.put("hits", hits);
        out.put("hit_rate_3d", evaluated == 0 ? null
                : Math.round((double) hits / evaluated * 10000.0) / 10000.0);
        out.put("state", state);
        out.put("recommended_action", recommendedAction);
        out.put("window", WINDOW);
        out.put("horizon_days", HORIZON);
        out.put("min_sample", MIN_SAMPLE);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("insufficient_sample", evaluated < MIN_SAMPLE);
        out.put("meta", meta);
        return out;
    }

    /** 信号 +3 交易日前向收益（%）；视野未到期/标的缺行情 → null 不判定。 */
    private Double forwardReturn(SignalRow signal) {
        List<LocalDate> datesAsc = partitionDatesAsc();
        int baseIdx = -1;
        for (int i = 0; i < datesAsc.size(); i++) {
            if (!datesAsc.get(i).isBefore(signal.tradeDate())) {
                baseIdx = i;
                break;
            }
        }
        if (baseIdx < 0 || baseIdx + HORIZON >= datesAsc.size()) {
            return null;
        }
        LocalDate baseDate = datesAsc.get(baseIdx);
        LocalDate targetDate = datesAsc.get(baseIdx + HORIZON);
        Double base = closeOf(baseDate, signal.symbol());
        Double target = closeOf(targetDate, signal.symbol());
        if (base == null || target == null || base == 0) {
            return null;
        }
        return (target - base) / base * 100;
    }

    /** 视线地板：最新分区日期（信号晚于它必然视野未到期，快速跳过）。 */
    private LocalDate horizonFloor() {
        List<LocalDate> dates = partitionDatesAsc();
        return dates.isEmpty() ? null : dates.get(dates.size() - 1);
    }

    private volatile List<LocalDate> datesCache;
    private final Map<LocalDate, Map<String, Double>> closeCache = new HashMap<>();

    private List<LocalDate> partitionDatesAsc() {
        List<LocalDate> cached = datesCache;
        if (cached == null) {
            cached = enriched.partitionDatesDesc().stream().sorted().toList();
            datesCache = cached;
        }
        return cached;
    }

    /** 分区级收盘缓存（一次评估内同分区只读一遍；overview 多注册共享）。 */
    private Double closeOf(LocalDate date, String symbol) {
        Map<String, Double> bySymbol;
        synchronized (closeCache) {
            bySymbol = closeCache.get(date);
            if (bySymbol == null) {
                bySymbol = new HashMap<>();
                for (var row : enriched.readPartitionAll(date)) {
                    bySymbol.putIfAbsent(row.symbol(), row.close());
                }
                closeCache.put(date, bySymbol);
            }
        }
        return bySymbol.get(symbol);
    }
}
