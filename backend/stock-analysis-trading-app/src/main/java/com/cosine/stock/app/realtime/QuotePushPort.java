package com.cosine.stock.app.realtime;

import com.cosine.stock.domain.market.SnapshotQuote;

import java.util.List;

/**
 * 行情推送端口（票12）：应用层轮询完成后向已订阅通道广播，
 * 实现位于 adapter（SSE emitter 注册表）。端口方向保持 app 不依赖 web 层。
 */
public interface QuotePushPort {

    /** 广播一轮 quotes_updated 事件（携带本轮快照；前端按事件名 invalidate 查询）。 */
    void pushQuotesUpdated(List<SnapshotQuote> quotes);
}
