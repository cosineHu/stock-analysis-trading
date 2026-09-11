package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.notify.executor.PushSubscribeCmdExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.dto.PushSubscribeCmd;
import com.cosine.stock.client.dto.PushSubscriptionVO;
import com.cosine.stock.client.dto.PushTestVO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 设置中心之 Web Push（票 M9-06，§11.3）：
 * <ul>
 *   <li>POST /api/settings/push/subscribe：浏览器 PushSubscription JSON（登录用户），
 *       幂等 upsert 到 push_subscriptions（V30）；</li>
 *   <li>GET  /api/settings/push/vapid-public：下发 VAPID 公钥（前端 SW 订阅用；
 *       未配置返回空串，前端据此隐藏订阅入口）；</li>
 *   <li>GET  /api/settings/push/subscriptions：当前用户设备清单（密钥不回显）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/settings/push")
public class PushController {

    private final PushSubscribeCmdExe pushSubscribeCmdExe;
    private final UserContextResolver userContextResolver;

    public PushController(PushSubscribeCmdExe pushSubscribeCmdExe,
                          UserContextResolver userContextResolver) {
        this.pushSubscribeCmdExe = pushSubscribeCmdExe;
        this.userContextResolver = userContextResolver;
    }

    /** 订阅（幂等 upsert）：endpoint 唯一，重复订阅覆盖归属与密钥。 */
    @PostMapping("/subscribe")
    public SingleResponse<PushSubscriptionVO> subscribe(@RequestBody PushSubscribeCmd cmd) {
        return SingleResponse.of(pushSubscribeCmdExe.subscribe(userContextResolver.currentUserId(), cmd));
    }

    /** VAPID 公钥下发面（base64url；未配置为空串，不抛）。 */
    @GetMapping("/vapid-public")
    public SingleResponse<String> vapidPublic() {
        return SingleResponse.of(pushSubscribeCmdExe.vapidPublicKey());
    }

    /** 当前用户已订阅设备（设置页清单；p256dh/auth 不回显）。 */
    @GetMapping("/subscriptions")
    public SingleResponse<List<PushSubscriptionVO>> subscriptions() {
        return SingleResponse.of(pushSubscribeCmdExe.list(userContextResolver.currentUserId()));
    }

    /** 测试推送（票 08）：向本人全部已订阅设备各推一条，扇出小结。 */
    @PostMapping("/test")
    public SingleResponse<PushTestVO> test() {
        return SingleResponse.of(pushSubscribeCmdExe.sendTest(userContextResolver.currentUserId()));
    }
}
