package com.cosine.stock.app.notify.gateway;

import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.infrastructure.notify.webpush.WebPushSender;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionEntity;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * web_push 渠道网关（票 M9-06）：M3 渠道面（{@link NotifyGateway}）的 Web Push
 * 实现——渠道实例只承载「哪个用户要收 Web Push」（config 为空，V30），投递时按
 * 渠道归属用户扇出到其在 push_subscriptions 的全部设备（浏览器订阅由
 * /api/settings/push/subscribe 落库，与本网关解耦）。
 *
 * <p>语义（对齐 webhook 网关口径）：
 * <ul>
 *   <li>VAPID 未配置（app.notify.webpush.*）→ ok=false「未配置」，不抛——渠道静默
 *       跳过，分发链不受影响；</li>
 *   <li>payload 为 JSON {@code {title, message, eventType}}（RFC 8291 aes128gcm 加密
 *       在 infrastructure WebPushSender 内完成）；</li>
 *   <li>多设备尽力而为：任一设备成功即 ok=true；单设备失败（含网络异常）不影响
 *       其余设备；404/410 = 订阅失效（浏览器已退订/推送服务过期），顺手清理订阅行；</li>
 *   <li>密钥/订阅材料不入日志与错误消息。</li>
 * </ul>
 */
@Component
public class PushDispatch implements NotifyGateway {

    private static final Logger log = LoggerFactory.getLogger(PushDispatch.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** RFC 8030：推送服务对已失效订阅返回 404/410。 */
    private static final Set<Integer> GONE_STATUSES = Set.of(404, 410);

    private final NotificationChannelRepository channelRepository;
    private final PushSubscriptionRepository subscriptionRepository;
    private final WebPushSender sender;

    public PushDispatch(NotificationChannelRepository channelRepository,
                        PushSubscriptionRepository subscriptionRepository,
                        WebPushSender sender) {
        this.channelRepository = channelRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.sender = sender;
    }

    @Override
    public Set<ChannelType> supports() {
        return Set.of(ChannelType.WEB_PUSH);
    }

    @Override
    public SendResult send(Delivery delivery) {
        if (!sender.configured()) {
            return new SendResult(false, "web push 未配置（app.notify.webpush.*）", 0);
        }
        long userId = channelRepository.findById(delivery.channelId())
                .map(NotificationChannelEntity::getUserId)
                .orElse(0L);
        if (userId <= 0) {
            return new SendResult(false, "渠道不存在", 0);
        }
        List<PushSubscriptionEntity> subscriptions = subscriptionRepository.findByUserId(userId);
        if (subscriptions.isEmpty()) {
            return new SendResult(false, "无已订阅设备", 0);
        }
        String payload = payloadOf(delivery);
        boolean anyOk = false;
        int failed = 0;
        long start = System.nanoTime();
        for (PushSubscriptionEntity subscription : subscriptions) {
            WebPushSender.PushResult result = sender.send(subscription.getEndpoint(),
                    subscription.getP256dh(), subscription.getAuth(), payload);
            if (result.ok()) {
                anyOk = true;
            } else {
                failed++;
                if (result.statusCode() != null && GONE_STATUSES.contains(result.statusCode())) {
                    subscriptionRepository.delete(subscription);   // 失效订阅清理
                }
            }
        }
        long latencyMs = (System.nanoTime() - start) / 1_000_000L;
        log.debug("web push fanout: channel={} devices={} ok={} failed={}",
                delivery.channelId(), subscriptions.size(), anyOk, failed);
        return anyOk
                ? new SendResult(true, null, latencyMs)
                : new SendResult(false, "全部设备投递失败（" + failed + "）", latencyMs);
    }

    /** 推送体：{title, message, eventType}（深链等扩展留前端 SW 票）。 */
    String payloadOf(Delivery delivery) {
        try {
            return JSON.writeValueAsString(java.util.Map.of(
                    "title", delivery.title() == null ? "" : delivery.title(),
                    "message", delivery.message() == null ? "" : delivery.message(),
                    "eventType", delivery.eventType().name()));
        } catch (Exception e) {
            // 序列化不可达（值均为可控字符串）；降级纯文本面
            return "{\"title\":\"通知\",\"message\":\""
                    + (delivery.message() == null ? "" : delivery.message().replace("\"", "'"))
                    + "\",\"eventType\":\"SYSTEM\"}";
        }
    }
}
