package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 板块资金流排行（M72——投资科学「资金流入」列的资金维度吸收件，用户授权
 * 补数据源）：东财 push2 clist f62 排行（行业 m:90+t:2 / 概念 m:90+t:3），
 * **东财板块体系**（BK 代码，与本仓 THS 板块口径不同源——UI 明示）。
 * 行记录复用 {@link EastmoneyClient.BoardFlow}（client 契约记录，app 不另造）。
 *
 * <p><b>last-good 平滑</b>（M72.1）：东财 push2 对单 IP 间歇性断连/限频
 * （2026-11-22 实证分钟级抖动——一次成功后连败数分钟自愈）；live 成功刷新
 * last-good，失败在 maxAgeMs 内回落（60s 内的 fresh 命中不重复取源），无缓存
 * 或超龄 → null（调用方 fail-closed 降级 available=false 如实标注，ADR-0003）。
 * 缓存仅内存（重启即空）。TtlMemo 不用的原因：其会把 loader 的 null 钉满 TTL，
 * 放大抖动期的不可用窗口。
 */
@Component
public class BoardFlowQryExe {

    private record Cached(List<EastmoneyClient.BoardFlow> rows, long atMillis) {}

    private final EastmoneyClient eastmoney;
    private final Clock clock;
    private final long maxAgeMs;
    private final Map<String, Cached> lastGood = new ConcurrentHashMap<>();

    public BoardFlowQryExe(EastmoneyClient eastmoney, Clock clock,
                           @Value("${app.board-flow.last-good-ttl-sec:600}") long lastGoodTtlSec) {
        this.eastmoney = eastmoney;
        this.clock = clock;
        this.maxAgeMs = lastGoodTtlSec * 1000L;
    }

    /** 行业/概念板块主力净流入排行·降序（TopN）；上游失败且无有效缓存 → null。 */
    public List<EastmoneyClient.BoardFlow> rank(String tag, int limit) {
        return rankOf(tag, limit, false);
    }

    /** 行业/概念板块主力净流入排行·升序（净流出靠前，M76 午盘简报流出侧）；同 last-good 语义。 */
    public List<EastmoneyClient.BoardFlow> rankLeast(String tag, int limit) {
        return rankOf(tag, limit, true);
    }

    private List<EastmoneyClient.BoardFlow> rankOf(String tag, int limit, boolean ascending) {
        String key = tag + ":" + limit + (ascending ? ":asc" : "");
        List<EastmoneyClient.BoardFlow> fresh = eastmoney.sectorFlowRank(tag, limit, ascending);
        if (fresh != null) {
            lastGood.put(key, new Cached(fresh, clock.millis()));
            return fresh;
        }
        Cached cached = lastGood.get(key);
        if (cached != null && clock.millis() - cached.atMillis() < maxAgeMs) {
            return cached.rows();
        }
        return null;
    }
}
