package com.cosine.stock.app.realtime.executor;

import com.cosine.stock.domain.market.SnapshotQuote;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 最新快照内存缓存（票12）：全局轮询每轮覆盖写入，SSE/查询端点共享读取。
 * lastFetchMillis 供 /api/intraday/status 的 quote_age_ms / last_fetch_ms。
 */
@Component
public class SnapshotCache {

    /** volatile 整体替换：读侧永不见 clear/putAll 之间的空窗（refresh 与定时 tick 可能并发） */
    private volatile Map<String, SnapshotQuote> latest = Map.of();
    private final AtomicLong lastFetchMillis = new AtomicLong(-1);
    private final Clock clock;

    public SnapshotCache(Clock clock) {
        this.clock = clock;
    }

    public void replaceAll(List<SnapshotQuote> quotes) {
        Map<String, SnapshotQuote> fresh = new ConcurrentHashMap<>();
        quotes.forEach(q -> fresh.put(q.symbol(), q));
        latest = fresh;
        lastFetchMillis.set(clock.millis());
    }

    public List<SnapshotQuote> rows() {
        return List.copyOf(latest.values());
    }

    public Collection<SnapshotQuote> values() {
        return latest.values();
    }

    public int size() {
        return latest.size();
    }

    /** 最近一次成功落缓存的时刻（epoch ms）；从未拉过 → -1。 */
    public long lastFetchMillis() {
        return lastFetchMillis.get();
    }

    /** 快照年龄（ms）；无数据 → null。 */
    public Long quoteAgeMs() {
        long last = lastFetchMillis.get();
        return last < 0 ? null : clock.millis() - last;
    }
}
