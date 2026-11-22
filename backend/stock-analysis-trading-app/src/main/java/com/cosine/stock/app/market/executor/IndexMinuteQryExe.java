package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import com.cosine.stock.infrastructure.provider.tencent.TencentClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 指数分时会话查询（M71——/api/index/minute 未接线空面的数据源补装，参考站
 * 「大盘分时」吸收件）：东财 push2his kline/get klt=1 **最新会话** live 直取，
 * 腾讯 minute/query 备用源兜底，不落盘不造数（ADR-0003）。
 *
 * <p><b>双源互备</b>：东财对单 IP 间歇性断连/限频（2026-11-22 实证
 * {@code header parser received no bytes}，同刻腾讯 200）——用户授权补腾讯/
 * 东财双源，主源失败转备用源，source 标签如实区分（eastmoney:kline_klt1 /
 * tencent:minute）。
 *
 * <p><b>last-good 平滑</b>：双源皆败在 maxAgeMs 内回落 last-good（会话日如实
 * 回显——UI 标数据日，超龄不装新鲜），无缓存或超龄 → null（调用方 fail-closed
 * 降级 unavailable）。缓存仅内存（重启即空），不写盘。历史分钟（date 参数）
 * 不在本执行器范围。
 */
@Component
public class IndexMinuteQryExe {

    /** 会话 + 来源标签（source 契约键的值；双源互备下如实区分）。 */
    public record Session(EastmoneyClient.MinuteSeries series, String source) {}

    private record Cached(Session session, long atMillis) {}

    private final EastmoneyClient eastmoney;
    private final TencentClient tencent;
    private final Clock clock;
    private final long maxAgeMs;
    private final Map<String, Cached> lastGood = new ConcurrentHashMap<>();

    public IndexMinuteQryExe(EastmoneyClient eastmoney, TencentClient tencent, Clock clock,
                             @Value("${app.index-minute.last-good-ttl-sec:1800}") long lastGoodTtlSec) {
        this.eastmoney = eastmoney;
        this.tencent = tencent;
        this.clock = clock;
        this.maxAgeMs = lastGoodTtlSec * 1000L;
    }

    /** 最新会话分钟序列 + 来源标签；双源皆败且无有效缓存 → null。 */
    public Session latestSession(String symbol) {
        EastmoneyClient.MinuteSeries fresh = eastmoney.minuteKlines(symbol, 300);
        if (fresh != null && !fresh.bars().isEmpty()) {
            Session s = new Session(fresh, "eastmoney:kline_klt1");
            lastGood.put(symbol, new Cached(s, clock.millis()));
            return s;
        }
        EastmoneyClient.MinuteSeries alt = tencent.minuteTrends(symbol);
        if (alt != null && !alt.bars().isEmpty()) {
            Session s = new Session(alt, "tencent:minute");
            lastGood.put(symbol, new Cached(s, clock.millis()));
            return s;
        }
        Cached cached = lastGood.get(symbol);
        if (cached != null && clock.millis() - cached.atMillis() < maxAgeMs) {
            return cached.session();
        }
        return null;
    }
}
