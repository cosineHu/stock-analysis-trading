package com.cosine.stock.adapter.web.realtime;

import com.cosine.stock.app.realtime.QuotePushPort;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * SSE emitter 注册表（票12）：user → 活跃连接列表。
 * 心跳：每 heartbeat-sec 广播注释行（: heartbeat），防中间层空闲断连；
 * 断连（onCompletion/onTimeout/onError）即注销——重连退避由客户端负责，
 * 服务端只需保证注销后可重新注册、同一用户重连不丢会话语义。
 */
@Component
public class SseEmitterRegistry implements QuotePushPort {

    private static final Logger log = LoggerFactory.getLogger(SseEmitterRegistry.class);

    /** 无过期：连接生命周期由心跳与客户端断开驱动。 */
    public static final long NO_TIMEOUT = 0L;

    private final RealtimeProperties properties;
    private final Map<String, List<SseEmitter>> byUser = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeatScheduler;

    public SseEmitterRegistry(RealtimeProperties properties) {
        this.properties = properties;
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sse-heartbeat");
            t.setDaemon(true);
            return t;
        });
        long heartbeatSec = Math.max(1, properties.getRealtime().getHeartbeatSec());
        this.heartbeatScheduler.scheduleAtFixedRate(this::heartbeatAll,
                heartbeatSec, heartbeatSec, TimeUnit.SECONDS);
    }

    /**
     * 注册新连接并完成握手（connected 注释 + retry 锚点）；
     * 超出单用户上限 → 返回 empty（调用方回 429）。
     * 握手 send 与心跳/推送共用同一把锁——SseEmitter.send 非线程安全，
     * 连接后 1 个心跳周期内的交错会破坏流。
     * emitter 完成后自动注销，配额随之释放（断线重连不占坑）。
     */
    public java.util.Optional<SseEmitter> register(String username) {
        synchronized (this) {
            List<SseEmitter> existing = byUser.computeIfAbsent(username, u -> new CopyOnWriteArrayList<>());
            existing.removeIf(e -> e == null);
            if (existing.size() >= properties.getRealtime().getMaxConnectionsPerUser()) {
                return java.util.Optional.empty();
            }
            SseEmitter emitter = new SseEmitter(NO_TIMEOUT);
            try {
                emitter.send(SseEmitter.event().comment("connected").reconnectTime(3000));
            } catch (java.io.IOException e) {
                emitter.completeWithError(e);
                return java.util.Optional.empty();
            }
            existing.add(emitter);
            Runnable deregister = () -> {
                existing.remove(emitter);
                if (existing.isEmpty()) {
                    byUser.remove(username, existing);
                }
            };
            emitter.onCompletion(deregister);
            emitter.onTimeout(deregister);
            emitter.onError(e -> deregister.run());
            return java.util.Optional.of(emitter);
        }
    }

    public int connectionCount(String username) {
        List<SseEmitter> list = byUser.get(username);
        return list == null ? 0 : list.size();
    }

    public int totalConnections() {
        return byUser.values().stream().mapToInt(List::size).sum();
    }

    /** 广播一轮 quotes_updated（api-contract §2.1：前端按事件名 invalidate，不细读 data）。 */
    @Override
    public void pushQuotesUpdated(List<SnapshotQuote> quotes) {
        broadcast(SseEmitter.event().name("quotes_updated")
                .data(toJson(quotes), MediaType.APPLICATION_JSON));
    }

    private void heartbeatAll() {
        broadcast(SseEmitter.event().comment("heartbeat"));
    }

    private void broadcast(SseEmitter.SseEventBuilder event) {
        for (List<SseEmitter> emitters : byUser.values()) {
            for (SseEmitter emitter : emitters) {
                try {
                    synchronized (emitter) {
                        emitter.send(event);
                    }
                } catch (IOException | IllegalStateException e) {
                    // 客户端已断开：立即注销，等待客户端退避重连
                    emitter.completeWithError(e);
                }
            }
        }
    }

    /** 轻量序列化（避免 app 层依赖 Jackson 树构造语义；字段与 SnapshotQuote 一致）。 */
    private static String toJson(List<SnapshotQuote> quotes) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < quotes.size(); i++) {
            SnapshotQuote q = quotes.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"symbol\":\"").append(q.symbol()).append('"');
            appendNum(sb, "last_price", q.lastPrice());
            appendNum(sb, "prev_close", q.prevClose());
            appendNum(sb, "open", q.open());
            appendNum(sb, "high", q.high());
            appendNum(sb, "low", q.low());
            appendNum(sb, "volume", q.volume());
            appendNum(sb, "amount", q.amount());
            appendNum(sb, "change_pct", q.changePct());
            if (q.epochMillis() != null) {
                sb.append(",\"timestamp\":").append(q.epochMillis());
            }
            sb.append('}');
        }
        return sb.append(']').toString();
    }

    private static void appendNum(StringBuilder sb, String field, Double value) {
        if (value != null) {
            sb.append(",\"").append(field).append("\":").append(value);
        }
    }

    @PreDestroy
    public void shutdown() {
        heartbeatScheduler.shutdownNow();
    }
}
