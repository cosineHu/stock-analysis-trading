package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 股指期货简报视图（M82——wangwang-etf「IF 股指期货板块」吸收件）：
 * IF 主力合约（040130）实时快照 + 沪深300 实时（1.000300）→ 基差
 * （点/百分比，贴水/升水如实标注）；活跃度 = 当日成交量/额 + 近 5 交易日
 * 区间合计（日 K 求和）。
 *
 * <p><b>无持仓量面</b>：东财 get 面无持仓量字段（f108 实测恒 0，契约 javadoc
 * 注明）——wangwang 的持仓量/持仓变化/前 20 会员持仓子面不落地。
 *
 * <p><b>fail-closed + last-good</b>：期货快照或指数快照任一不可得 → 60s 内
 * 回落上一次成功值，超龄/无缓存 → available=false（不臆造，ADR-0003；
 * last-good 单键模式同 BoardFlow/IndexMinute 口径，失败不写缓存不钉 null）。
 */
@Component
public class FuturesViewExe {

    /** IF 主力合约（东财代码；clist fs=m:8 实测）。 */
    public static final String IF_MAIN = "040130";
    /** 基差分母：沪深300 指数 secid。 */
    public static final String CSI300_SECID = "1.000300";
    /** 历史分位窗口（wangwang T4/T10 同期限口径近似：近 N 期日收盘基差）。 */
    public static final int[] PERCENTILE_WINDOWS = {4, 10};

    private record Cached(Map<String, Object> body, long atMillis) {
    }

    private final EastmoneyClient eastmoney;
    private final Clock clock;
    private final long maxAgeMs;
    private volatile Cached lastGood;
    /** 近 5 日合计子面缓存（日级数据——futuresDaily 走 push2his 抖动面，抖动期回落上次值）。 */
    private volatile Map<String, Object> lastWindow;
    /** 基差分位子面缓存（同上，日级；分位序列每日收盘才变）。 */
    private volatile Map<String, Object> lastPercentile;

    public FuturesViewExe(EastmoneyClient eastmoney, Clock clock,
                          @Value("${app.futures.last-good-ttl-sec:120}") long lastGoodTtlSec) {
        this.eastmoney = eastmoney;
        this.clock = clock;
        this.maxAgeMs = lastGoodTtlSec * 1000L;
    }

    /** IF 简报（基差 + 活跃度）；上游不可得且无有效缓存 → available=false。 */
    public Map<String, Object> ifBrief() {
        EastmoneyClient.FuturesQuote fut = eastmoney.futuresQuote(IF_MAIN);
        EastmoneyClient.IndexRealtime idx = eastmoney.indexRealtime(CSI300_SECID);
        if (fut == null || fut.price() == null || idx == null || idx.price() == null) {
            Cached cached = lastGood;
            if (cached != null && clock.millis() - cached.atMillis() < maxAgeMs) {
                return withStale(cached.body());
            }
            return Map.of("available", false,
                    "note", "期货/指数实时面暂不可用（数据源抖动），不臆造数字");
        }
        Map<String, Object> body = assemble(fut, idx, eastmoney.futuresDaily(IF_MAIN, 10));
        lastGood = new Cached(body, clock.millis());
        return body;
    }

    /** 活跃度窗口子面（日 K 求和；上游失败/不足 5 日 → null，调用方回落缓存）。 */
    private Map<String, Object> assembleWindow(List<EastmoneyClient.FuturesDay> daily) {
        if (daily == null || daily.size() < 5) {
            return null;
        }
        List<EastmoneyClient.FuturesDay> tail5 = daily.subList(daily.size() - 5, daily.size());
        double vol = 0;
        double amt = 0;
        boolean any = false;
        for (var d : tail5) {
            if (d.volume() != null) {
                vol += d.volume();
                any = true;
            }
            if (d.amount() != null) {
                amt += d.amount();
            }
        }
        if (!any) {
            return null;
        }
        Map<String, Object> window = new LinkedHashMap<>();
        window.put("days", 5);
        window.put("volume_sum", vol);
        window.put("amount_sum_yi", Math.round(amt / 1e8 * 100.0) / 100.0);
        return window;
    }

    private Map<String, Object> assemble(EastmoneyClient.FuturesQuote fut,
                                         EastmoneyClient.IndexRealtime idx,
                                         List<EastmoneyClient.FuturesDay> daily) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", true);
        out.put("stale", false);

        Map<String, Object> ifMap = new LinkedHashMap<>();
        ifMap.put("code", fut.code());
        ifMap.put("name", fut.name());
        ifMap.put("price", fut.price());
        ifMap.put("change_pct", fut.changePct());
        ifMap.put("open", fut.open());
        ifMap.put("high", fut.high());
        ifMap.put("low", fut.low());
        ifMap.put("volume", fut.volume());
        ifMap.put("amount_yi", fut.amount() == null ? null : fut.amount() / 1e8);
        out.put("if", ifMap);

        Map<String, Object> csi = new LinkedHashMap<>();
        csi.put("price", idx.price());
        csi.put("change_pct", idx.changePct());
        out.put("csi300", csi);

        double basis = fut.price() - idx.price();
        double basisPct = basis / idx.price() * 100;
        Map<String, Object> basisMap = new LinkedHashMap<>();
        basisMap.put("points", Math.round(basis * 100.0) / 100.0);
        basisMap.put("pct", Math.round(basisPct * 100.0) / 100.0);
        basisMap.put("state", basis < 0 ? "贴水" : basis > 0 ? "升水" : "平水");
        out.put("basis", basisMap);

        Map<String, Object> window = assembleWindow(daily);
        if (window != null) {
            lastWindow = window;
        }
        // 抖动期回落上次成功值（日级数据无时效风险；首次未成功如实空——前端不渲染行）
        out.put("activity_window", lastWindow != null ? lastWindow : Map.of());

        // M83 基差历史分位（实时基差 vs 近 N 期日收盘基差；窗口序列独立取）
        Map<String, Object> percentile = assemblePercentile(basis);
        if (percentile != null) {
            lastPercentile = percentile;
        }
        out.put("basis_percentile", lastPercentile != null ? lastPercentile : Map.of());

        Long ts = fut.quotedAt() != null ? fut.quotedAt() : idx.quotedAt();
        if (ts != null) {
            out.put("quoted_at", DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(ZoneId.of("Asia/Shanghai"))
                    .format(Instant.ofEpochSecond(ts)));
        }
        return out;
    }

    /**
     * 基差分位子面（M83；wangwang「T4/T10 分别只与同期限历史比较」口径近似）：
     * 实时基差在近 4/10 期日收盘基差序列（含今日实时值）中的分位——0=历史最贴水、
     * 100=最升水。序列不足窗口 → 该窗如实缺（不硬算）。
     */
    private Map<String, Object> assemblePercentile(double currentBasis) {
        List<EastmoneyClient.FuturesDay> futHist = eastmoney.futuresDaily(IF_MAIN, 40);
        List<EastmoneyClient.FuturesDay> idxHist = eastmoney.dailyKline(CSI300_SECID, 40);
        if (futHist == null || idxHist == null) {
            return null;
        }
        Map<String, Double> idxClose = new LinkedHashMap<>();
        for (var d : idxHist) {
            if (d.close() != null) {
                idxClose.put(d.date(), d.close());
            }
        }
        List<Double> histBasis = new java.util.ArrayList<>();
        for (var d : futHist) {
            Double ic = idxClose.get(d.date());
            if (d.close() != null && ic != null && ic != 0) {
                histBasis.add(d.close() - ic);
            }
        }
        return basisPercentile(currentBasis, histBasis, PERCENTILE_WINDOWS);
    }

    /** 基差分位纯函数（static 供锁测；窗口样本不足 → 该窗如实缺；全缺 → null）。 */
    static Map<String, Object> basisPercentile(double currentBasis, List<Double> histBasis,
                                               int[] windows) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int w : windows) {
            if (histBasis.size() < w) {
                continue;
            }
            List<Double> recent = histBasis.subList(histBasis.size() - w, histBasis.size());
            List<Double> pooled = new java.util.ArrayList<>(recent);
            pooled.add(currentBasis);
            int below = 0;
            for (double v : pooled) {
                if (v < currentBasis) {
                    below++;
                }
            }
            int rank = below + 1;                       // 1=最贴水
            int n = pooled.size();
            double pct = Math.round((rank - 1) * 100.0 / (n - 1) * 10.0) / 10.0;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("samples", n);
            row.put("rank", rank);
            row.put("pct", pct);
            out.put("t" + w, row);
        }
        return out.isEmpty() ? null : out;
    }

    /** 回落值如实标注 stale=true（数据可能落后，不冒充实时）。 */
    private Map<String, Object> withStale(Map<String, Object> body) {
        if (!Boolean.TRUE.equals(body.get("available"))) {
            return body;
        }
        Map<String, Object> out = new LinkedHashMap<>(body);
        out.put("stale", true);
        return out;
    }
}
