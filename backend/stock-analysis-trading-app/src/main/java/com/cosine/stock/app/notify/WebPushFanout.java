package com.cosine.stock.app.notify;

import com.cosine.stock.infrastructure.notify.webpush.WebPushSender;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionEntity;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionRepository;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * Web Push 设备扇出（架构巡检 C8 归一，2026-09-11）：向某用户全部已订阅设备推
 * 一条 payload 的唯一动作——尽力而为（单设备失败不影响其余）+ 404/410 失效订阅
 * 顺手清理。渠道分发面（notify.gateway.PushDispatch）与设置中心测试推送
 * （PushSubscribeCmdExe#sendTest）共用本循环，「同口径」由结构保证而非注释维持；
 * 信封语义（未配置文案/无设备文案/结果视图映射）留各调用方。
 *
 * <p>密钥/订阅材料不入日志与错误消息（票09 口径）。
 */
@Component
public class WebPushFanout {

    /** RFC 8030：推送服务对已失效订阅返回 404/410（唯一 HOME，原两处重复定义删除）。 */
    static final Set<Integer> GONE_STATUSES = Set.of(404, 410);

    private final PushSubscriptionRepository subscriptions;
    private final WebPushSender sender;

    public WebPushFanout(PushSubscriptionRepository subscriptions, WebPushSender sender) {
        this.subscriptions = subscriptions;
        this.sender = sender;
    }

    /** 渠道是否可用（VAPID 密钥齐备）——调用方信封文案分支用。 */
    public boolean configured() {
        return sender.configured();
    }

    /** 扇出小结：ok+failed=total（failed 含已清理的失效订阅）；latencyMs 为全程耗时。 */
    public record FanoutResult(int total, int ok, int failed, long latencyMs) {
    }

    /** 向 userId 全部设备各推一条 payload；未配置/网络异常以 failed 计数表达，绝不抛出。 */
    public FanoutResult fanout(long userId, String payload) {
        List<PushSubscriptionEntity> list = subscriptions.findByUserId(userId);
        int ok = 0;
        int failed = 0;
        long start = System.nanoTime();
        for (PushSubscriptionEntity subscription : list) {
            WebPushSender.PushResult result = sender.send(subscription.getEndpoint(),
                    subscription.getP256dh(), subscription.getAuth(), payload);
            if (result.ok()) {
                ok++;
            } else {
                failed++;
                if (result.statusCode() != null && GONE_STATUSES.contains(result.statusCode())) {
                    subscriptions.delete(subscription);
                }
            }
        }
        return new FanoutResult(list.size(), ok, failed, (System.nanoTime() - start) / 1_000_000L);
    }
}
