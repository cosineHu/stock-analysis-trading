package com.cosine.stock.app.notify.gateway;

import com.cosine.stock.app.notify.WebPushFanout;
import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelEntity;
import com.cosine.stock.infrastructure.storage.notify.NotificationChannelRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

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

    private final NotificationChannelRepository channelRepository;
    private final WebPushFanout fanout;

    public PushDispatch(NotificationChannelRepository channelRepository, WebPushFanout fanout) {
        this.channelRepository = channelRepository;
        this.fanout = fanout;
    }

    @Override
    public Set<ChannelType> supports() {
        return Set.of(ChannelType.WEB_PUSH);
    }

    @Override
    public SendResult send(Delivery delivery) {
        if (!fanout.configured()) {
            return new SendResult(false, "web push 未配置（app.notify.webpush.*）", 0);
        }
        long userId = channelRepository.findById(delivery.channelId())
                .map(NotificationChannelEntity::getUserId)
                .orElse(0L);
        if (userId <= 0) {
            return new SendResult(false, "渠道不存在", 0);
        }
        String payload = payloadOf(delivery);
        WebPushFanout.FanoutResult r = fanout.fanout(userId, payload);
        if (r.total() == 0) {
            return new SendResult(false, "无已订阅设备", 0);
        }
        log.debug("web push fanout: channel={} devices={} ok={} failed={}",
                delivery.channelId(), r.total(), r.ok(), r.failed());
        return r.ok() > 0
                ? new SendResult(true, null, r.latencyMs())
                : new SendResult(false, "全部设备投递失败（" + r.failed() + "）", r.latencyMs());
    }

    /**
     * 推送体：{title, message, eventType, path}。
     *
     * <p><b>M97：补上 {@code path} 深链</b>。移动端 SW（`public/push-sw.js` 的
     * {@code notificationclick}）早已消费 {@code data.path} 做「点通知跳对应页」，
     * 但后端此前从不产出该字段——于是所有推送点开都落到 {@code || '/m/'} 默认值
     * 即首页。这是半截实现：消费端就绪、生产端缺位。按事件类型映射到移动端路由
     * （路由清单见 {@code frontend/mobile/src/App.tsx}）。
     *
     * <p>映射原则：跳到「能处理这条通知的最相关页面」——
     * MONITOR_HIT→告警页（阈值命中，看规则与历史）、ABNORMAL→异动雷达、
     * REPORT_READY→日报页、BACKTEST_DONE→实验室战报、SYSTEM/TEST→首页。
     * 用 {@code /m/} 前缀：SW 的 navigate/openWindow 走绝对路径，托管面是 /m/。
     */
    String payloadOf(Delivery delivery) {
        String path = mobilePathFor(delivery.eventType());
        try {
            return JSON.writeValueAsString(Map.of(
                    "title", delivery.title() == null ? "" : delivery.title(),
                    "message", delivery.message() == null ? "" : delivery.message(),
                    "eventType", delivery.eventType().name(),
                    "path", path));
        } catch (Exception e) {
            // 序列化不可达（值均为可控字符串）；降级纯文本面
            return "{\"title\":\"通知\",\"message\":\""
                    + (delivery.message() == null ? "" : delivery.message().replace("\"", "'"))
                    + "\",\"eventType\":\"SYSTEM\",\"path\":\"/m/\"}";
        }
    }

    /** 事件类型 → 移动端深链（M97；未知/系统类一律首页）。 */
    static String mobilePathFor(EventType type) {
        if (type == null) {
            return "/m/";
        }
        return switch (type) {
            case MONITOR_HIT -> "/m/alerts";
            case ABNORMAL -> "/m/abnormal";
            case REPORT_READY -> "/m/daily";
            case BACKTEST_DONE -> "/m/lab";
            case SYSTEM, TEST -> "/m/";
        };
    }
}
