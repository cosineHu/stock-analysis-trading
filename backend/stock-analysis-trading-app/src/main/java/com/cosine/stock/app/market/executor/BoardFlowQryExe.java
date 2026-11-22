package com.cosine.stock.app.market.executor;

import com.cosine.stock.app.common.TtlMemo;
import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/**
 * 板块资金流排行（M72——投资科学「资金流入」列的资金维度吸收件，用户授权
 * 补数据源）：东财 push2 clist f62 排行（行业 m:90+t:2 / 概念 m:90+t:3），
 * **东财板块体系**（BK 代码，与本仓 THS 板块口径不同源——UI 明示）。
 * 行记录复用 {@link EastmoneyClient.BoardFlow}（client 契约记录，app 不另造）。
 *
 * <p>60s TtlMemo 缓存（heatmap 同款礼貌口径）；上游失败 → null（调用方
 * fail-closed 降级 available=false 如实标注，ADR-0003）。
 */
@Component
public class BoardFlowQryExe {

    private final EastmoneyClient eastmoney;
    private final Clock clock;
    private final TtlMemo.Keyed<String, List<EastmoneyClient.BoardFlow>> memo;

    public BoardFlowQryExe(EastmoneyClient eastmoney, Clock clock) {
        this.eastmoney = eastmoney;
        this.clock = clock;
        this.memo = new TtlMemo.Keyed<>(60_000L, clock, 8);
    }

    /** 行业/概念板块主力净流入排行（TopN）；上游失败 → null。 */
    public List<EastmoneyClient.BoardFlow> rank(String tag, int limit) {
        return memo.get(tag + ":" + limit, k -> eastmoney.sectorFlowRank(tag, limit));
    }
}
