package com.cosine.stock.app.notify.executor;

import com.cosine.stock.app.notify.gateway.NotifyGateway;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.domain.notify.QuietHours;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 通知分发（票17 AC4/AC5）：事件 → 路由 → 多渠道投递。
 *
 * <p>语义（文档化策略）：
 * <ul>
 *   <li>quiet（免打扰）：route 配置了 quiet_start/quiet_end 且当前时刻（注入时钟）在
 *       窗口内 → 本次事件 <b>deferred（静默丢弃 + 计数，不入队补发）</b> —— M1 口径，
 *       补发队列留给 M2；时钟注入使边界可测；</li>
 *   <li>throttle（聚合）：同 (userId, eventType) 路由 throttle_sec 窗口内的后续事件被
 *       <b>聚合（丢弃 + 计数）</b>，窗口过后的下一条事件正常发出；last-sent 为进程内
 *       内存态（重启即重置，可接受）；时钟注入使窗口可测；</li>
 *   <li>判定顺序：quiet 先于 throttle（免打扰窗口内不计 throttle 状态）；</li>
 *   <li>投递按渠道逐个进行，单渠道失败不影响其他渠道；任一渠道被实际投递即记
 *       last-sent（按尝试节流，而非按成功）。</li>
 * </ul>
 */
@Component
public class NotifyDispatchExe implements SystemEventRouter {

    private static final Logger log = LoggerFactory.getLogger(NotifyDispatchExe.class);

    /** 单渠道投递结果。 */
    public record ChannelResult(long channelId, boolean ok, String error) {
    }

    /** 一次分发结果：sent/throttled/deferred 互斥（多渠道结果随附）。 */
    public record Outcome(boolean sent, boolean throttled, boolean deferred,
                          List<ChannelResult> channels) {
    }

    private final NotificationRouteStore routeStore;
    private final NotificationChannelRepository channelRepository;
    private final UserSecretProvider secretProvider;
    private final Map<ChannelType, NotifyGateway> gateways = new LinkedHashMap<>();
    private final Clock clock;

    /** last-sent（key = userId:eventType）+ 聚合/免打扰丢弃计数（观测用，内存态）。 */
    private final Map<String, Instant> lastSentAt = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> aggregatedCount = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> deferredCount = new ConcurrentHashMap<>();

    public NotifyDispatchExe(NotificationRouteStore routeStore,
                             NotificationChannelRepository channelRepository,
                             UserSecretProvider secretProvider,
                             List<NotifyGateway> gatewayList,
                             Clock clock) {
        this.routeStore = routeStore;
        this.channelRepository = channelRepository;
        this.secretProvider = secretProvider;
        for (NotifyGateway gateway : gatewayList) {
            gateway.supports().forEach(type -> gateways.put(type, gateway));
        }
        this.clock = clock;
    }

    /** 分发一条事件；无路由/路由停用 → sent=false 且不计入任何策略。 */
    public Outcome dispatch(long userId, EventType eventType, String title, String message) {
        return dispatch(userId, eventType, title, message, null);
    }

    /**
     * 分发一条事件（票 M5-05 渠道类型过滤变体）：channelFilter = null 与无参重载完全
     * 同语义；非空时仅投递路由渠道中「类型命中」的实例（订阅偏好外的渠道静默跳过，
     * 不计失败）。路由查找/免打扰/节流/secret 合并链路不变（M3 语义原样）。
     * 报告订阅（report.subscribe.channels）以此收敛外推面。
     */
    public Outcome dispatch(long userId, EventType eventType, String title, String message,
                            Set<ChannelType> channelFilter) {
        NotificationRouteStore.NotifyRoute route =
                routeStore.find(userId, eventType.name()).orElse(null);
        if (route == null || !route.enabled()) {
            return new Outcome(false, false, false, List.of());
        }

        // 免打扰（AC5）：窗口内 → deferred，不发送（策略见类注释）
        if (route.quietStart() != null && route.quietEnd() != null) {
            LocalTime now = LocalTime.now(clock);
            if (new QuietHours(route.quietStart(), route.quietEnd()).contains(now)) {
                deferred(userId, eventType).incrementAndGet();
                log.debug("notify deferred (quiet hours): user={} event={}", userId, eventType);
                return new Outcome(false, false, true, List.of());
            }
        }

        // throttle 聚合（AC4）：窗口内 → 聚合丢弃 + 计数
        String key = userId + ":" + eventType.name();
        Instant now = clock.instant();
        if (route.throttleSec() > 0) {
            Instant last = lastSentAt.get(key);
            if (last != null && now.isBefore(last.plusSeconds(route.throttleSec()))) {
                aggregated(userId, eventType).incrementAndGet();
                log.debug("notify aggregated (throttle): user={} event={}", userId, eventType);
                return new Outcome(false, true, false, List.of());
            }
        }

        List<ChannelResult> results = deliver(userId, route, eventType, title, message, channelFilter);
        lastSentAt.put(key, now);   // 按尝试节流：无论单渠道成败，窗口即起算
        boolean anyOk = results.stream().anyMatch(ChannelResult::ok);
        log.debug("notify dispatched: user={} event={} channels={} anyOk={}",
                userId, eventType, results.size(), anyOk);
        return new Outcome(anyOk, false, false, List.copyOf(results));
    }

    /** {@link SystemEventRouter}：SYSTEM 桥固定以 SYSTEM 事件分发（票17 AC6）。 */
    @Override
    public void route(long userId, String title, String message) {
        dispatch(userId, EventType.SYSTEM, title, message);
    }

    /** 聚合丢弃计数（观测；内存态）。 */
    public long aggregatedCount(long userId, EventType eventType) {
        return aggregated(userId, eventType).get();
    }

    /** 免打扰丢弃计数（观测；内存态）。 */
    public long deferredCount(long userId, EventType eventType) {
        return deferred(userId, eventType).get();
    }

    private List<ChannelResult> deliver(long userId, NotificationRouteStore.NotifyRoute route,
                                        EventType eventType, String title, String message,
                                        Set<ChannelType> channelFilter) {
        List<ChannelResult> results = new ArrayList<>();
        for (long channelId : route.channelIds()) {
            NotificationChannelEntity channel = channelRepository.findById(channelId)
                    .filter(c -> c.getUserId() != null && c.getUserId() == userId)
                    .orElse(null);
            if (channel == null || !channel.isEnabled()) {
                results.add(new ChannelResult(channelId, false, "渠道不存在/停用/不属于本人"));
                continue;
            }
            ChannelType type;
            try {
                type = ChannelType.from(channel.getChannelType());
            } catch (RuntimeException e) {
                results.add(new ChannelResult(channelId, false, "未知渠道类型"));
                continue;
            }
            if (channelFilter != null && !channelFilter.contains(type)) {
                continue;   // 订阅偏好外渠道类型：静默跳过（不计失败，票 M5-05）
            }
            NotifyGateway gateway = gateways.get(type);
            if (gateway == null) {
                if (type == ChannelType.ANDROID_VENDOR) {
                    // M10a 票02：android_vendor 枚举先落（Gateway M10b 实接极光聚合），
                    // 未实现网关期间静默跳过（不产生「无可用网关」失败记录）
                    continue;
                }
                results.add(new ChannelResult(channelId, false, "无可用网关"));
                continue;
            }
            Map<String, String> config = configOf(channel);
            String secret = secretProvider.plainValue(userId, NotifyChannelCmdExe.secretProviderKey(channelId))
                    .map(NotifyDispatchExe::secretValueOf)
                    .orElse(null);
            try {
                NotifyGateway.SendResult sent = gateway.send(new NotifyGateway.Delivery(
                        channelId, type, config, secret, eventType, title, message));
                results.add(new ChannelResult(channelId, sent.ok(), sent.error()));
            } catch (Exception e) {
                results.add(new ChannelResult(channelId, false,
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
        return results;
    }

    private static Map<String, String> configOf(NotificationChannelEntity channel) {
        try {
            return NotifyChannelCmdExe.configMapFromJson(channel.getConfig());
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /** 敏感 secret 是打包 JSON（{"secret":...}/{"password":...}），取唯一值；非 JSON 按原文。 */
    private static String secretValueOf(String secretJson) {
        try {
            JsonNode root =
                    new ObjectMapper().readTree(secretJson);
            if (root.isObject()) {
                var names = root.fieldNames();
                if (names.hasNext()) {
                    return root.get(names.next()).asText();
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 按原文
        }
        return secretJson;
    }

    private AtomicLong aggregated(long userId, EventType eventType) {
        return aggregatedCount.computeIfAbsent(userId + ":" + eventType.name(),
                k -> new AtomicLong());
    }

    private AtomicLong deferred(long userId, EventType eventType) {
        return deferredCount.computeIfAbsent(userId + ":" + eventType.name(),
                k -> new AtomicLong());
    }
}
