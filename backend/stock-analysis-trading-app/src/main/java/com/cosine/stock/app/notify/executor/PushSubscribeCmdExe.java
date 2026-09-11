package com.cosine.stock.app.notify.executor;

import com.cosine.stock.client.dto.PushSubscribeCmd;
import com.cosine.stock.client.dto.PushSubscriptionVO;
import com.cosine.stock.client.dto.PushTestVO;
import com.cosine.stock.client.exception.NotifyErrors;
import com.cosine.stock.infrastructure.notify.webpush.WebPushSender;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionEntity;
import com.cosine.stock.infrastructure.storage.notify.PushSubscriptionRepository;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * Web Push 订阅 CRUD（票 M9-06）：POST /api/settings/push/subscribe 存 per-user
 * 订阅（push_subscriptions，V30）；GET /api/settings/push/vapid-public 下发 VAPID
 * 公钥（未配置返回空串，前端据此隐藏订阅入口——不做配置面 500）。
 *
 * <p>校验（fail-closed，NOTIFY-002）：
 * <ul>
 *   <li>endpoint：http(s) 绝对地址且 ≤1000；RFC 8030 要求 https，仅本机环回
 *       （localhost/127.0.0.1）放行 http——FlowTest/WireMock 与本地联调窄缝；</li>
 *   <li>p256dh：base64url 解码须为 65 字节未压缩点（0x04 前缀，P-256）；</li>
 *   <li>auth：base64url 解码须为 16 字节（RFC 8291 认证密钥定长）。</li>
 * </ul>
 *
 * <p>upsert 语义：UNIQUE(endpoint)——同设备重复订阅幂等；endpoint 已存在时
 * user_id/密钥覆盖写（设备归属随最后一次订阅转移；浏览器 keys 刷新同样覆盖）。
 */
@Component
public class PushSubscribeCmdExe {

    /** RFC 8291：auth secret 定长 16 字节。 */
    static final int AUTH_LENGTH = 16;
    /** P-256 未压缩点：0x04 || X(32) || Y(32)。 */
    static final int P256DH_LENGTH = 65;
    static final int ENDPOINT_MAX = 1000;
    /** RFC 8030：推送服务对已失效订阅返回 404/410（与 PushDispatch 同口径，顺手清理）。 */
    private static final Set<Integer> GONE_STATUSES = Set.of(404, 410);

    private final PushSubscriptionRepository repository;
    private final WebPushSender sender;

    public PushSubscribeCmdExe(PushSubscriptionRepository repository, WebPushSender sender) {
        this.repository = repository;
        this.sender = sender;
    }

    /** 订阅（幂等 upsert）：合法即落库，返回订阅视图（不含密钥材料）。 */
    public PushSubscriptionVO subscribe(long userId, PushSubscribeCmd cmd) {
        if (cmd == null) {
            throw NotifyErrors.schemaInvalid("body", "订阅请求体缺失");
        }
        String endpoint = validateEndpoint(cmd.endpoint());
        Keys keys = validateKeys(cmd.keys());
        PushSubscriptionEntity saved = repository.findByEndpoint(endpoint)
                .map(existing -> existing.reassign(userId, keys.p256dh(), keys.auth()))
                .map(repository::save)
                .orElseGet(() -> repository.save(
                        new PushSubscriptionEntity(userId, endpoint, keys.p256dh(), keys.auth())));
        return new PushSubscriptionVO(saved.getId(), saved.getEndpoint(), saved.getCreatedAt());
    }

    /** 本用户全部订阅（设置页设备清单；密钥不回显）。 */
    public List<PushSubscriptionVO> list(long userId) {
        return repository.findByUserId(userId).stream()
                .map(s -> new PushSubscriptionVO(s.getId(), s.getEndpoint(), s.getCreatedAt()))
                .toList();
    }

    /** VAPID 公钥下发面（未配置 = 空串，不抛——前端按空值隐藏入口）。 */
    public String vapidPublicKey() {
        return sender.publicKey();
    }

    /**
     * 测试推送（票 08）：向当前用户全部已订阅设备各推一条，扇出小结返回。
     * 与渠道分发链（PushDispatch）同口径：未配置/无设备不抛，failed 计数表达；
     * 404/410 失效订阅顺手清理。payload 与渠道面同形 {@code {title,message,eventType}}，
     * SW 深链按 eventType=SYSTEM 落首页。
     */
    public PushTestVO sendTest(long userId) {
        List<PushSubscriptionEntity> subscriptions = repository.findByUserId(userId);
        if (!sender.configured() || subscriptions.isEmpty()) {
            return new PushTestVO(subscriptions.size(), 0, subscriptions.size());
        }
        String payload = "{\"title\":\"量化工作台\",\"message\":\"测试推送 "
                + Instant.now() + "：通知链路已打通\",\"eventType\":\"SYSTEM\"}";
        int ok = 0;
        int failed = 0;
        for (PushSubscriptionEntity subscription : subscriptions) {
            WebPushSender.PushResult result = sender.send(subscription.getEndpoint(),
                    subscription.getP256dh(), subscription.getAuth(), payload);
            if (result.ok()) {
                ok++;
            } else {
                failed++;
                if (result.statusCode() != null && GONE_STATUSES.contains(result.statusCode())) {
                    repository.delete(subscription);
                }
            }
        }
        return new PushTestVO(subscriptions.size(), ok, failed);
    }

    record Keys(String p256dh, String auth) {
    }

    /** endpoint fail-closed 校验（返回 trim 后的合法值）。 */
    static String validateEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            throw NotifyErrors.schemaInvalid("endpoint", "必填字段缺失");
        }
        String endpoint = raw.trim();
        if (endpoint.length() > ENDPOINT_MAX) {
            throw NotifyErrors.schemaInvalid("endpoint", "超长（>" + ENDPOINT_MAX + "）");
        }
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw NotifyErrors.schemaInvalid("endpoint", "非合法 URI");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw NotifyErrors.schemaInvalid("endpoint", "须为 http(s) 推送服务地址");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        boolean loopback = host.equals("localhost") || host.equals("127.0.0.1");
        if (!scheme.equals("https") && !loopback) {
            throw NotifyErrors.schemaInvalid("endpoint", "推送服务须为 https（仅本机环回放行 http）");
        }
        return endpoint;
    }

    /** 密钥材料 fail-closed 校验（base64url 形态/长度逐项硬校验）。 */
    static Keys validateKeys(PushSubscribeCmd.Keys raw) {
        if (raw == null) {
            throw NotifyErrors.schemaInvalid("keys", "必填字段缺失");
        }
        return new Keys(validateBase64Url("keys.p256dh", raw.p256dh(), P256DH_LENGTH, true),
                validateBase64Url("keys.auth", raw.auth(), AUTH_LENGTH, false));
    }

    private static String validateBase64Url(String field, String raw, int decodedLength,
                                            boolean requireUncompressedPoint) {
        if (raw == null || raw.isBlank()) {
            throw NotifyErrors.schemaInvalid(field, "必填字段缺失");
        }
        byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(raw.trim());
        } catch (IllegalArgumentException e) {
            throw NotifyErrors.schemaInvalid(field, "须为 base64url 编码");
        }
        if (decoded.length != decodedLength) {
            throw NotifyErrors.schemaInvalid(field,
                    "解码后须为 " + decodedLength + " 字节，收到: " + decoded.length);
        }
        if (requireUncompressedPoint && decoded[0] != 0x04) {
            throw NotifyErrors.schemaInvalid(field, "须为 0x04 前缀的未压缩 EC 点");
        }
        return raw.trim();
    }
}
