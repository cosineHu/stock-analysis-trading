package com.cosine.stock.app.notify.executor;

import com.cosine.stock.client.dto.DeviceRegisterCmd;
import com.cosine.stock.client.dto.DeviceTokenVO;
import com.cosine.stock.client.exception.NotifyErrors;
import com.cosine.stock.infrastructure.storage.notify.DeviceTokenEntity;
import com.cosine.stock.infrastructure.storage.notify.DeviceTokenStore;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Set;

/**
 * App 推送注册执行器（M10a 票02，§11.5-2）：POST /api/devices/register（Bearer），
 * UNIQUE(user_id, platform, channel) 幂等 upsert——重复注册覆盖 token/app_version
 * （status 回 ACTIVE），一行一设备通道。分发 Gateway（极光聚合）M10b 实接，本期
 * 仅落库面；ANDROID_VENDOR 渠道分发在 NotifyDispatchExe 静默跳过。
 *
 * <p>platform/channel 枚举白名单（fail-closed，M10a Android 先行）：platform
 * android/ios（iOS M10b），channel jpush（聚合通道标识——与 notify 渠道类型
 * ChannelType.ANDROID_VENDOR 是两个维度：前者是注册行维度，后者是分发渠道类型）。
 */
@Component
public class DeviceExe {

    static final Set<String> PLATFORMS = Set.of("android", "ios");
    static final Set<String> CHANNELS = Set.of("jpush");
    /** token 列 TEXT 无上限，fail-closed 滥用护栏。 */
    static final int TOKEN_MAX = 4096;
    /** app_version 列宽（VARCHAR(32)）。 */
    static final int APP_VERSION_MAX = 32;

    private final DeviceTokenStore deviceTokenStore;
    private final Clock clock;

    public DeviceExe(DeviceTokenStore deviceTokenStore, Clock clock) {
        this.deviceTokenStore = deviceTokenStore;
        this.clock = clock;
    }

    /** 注册（幂等 upsert）：合法即落库，返回注册视图（registration id 不回显）。 */
    public DeviceTokenVO register(long userId, DeviceRegisterCmd cmd) {
        if (cmd == null) {
            throw NotifyErrors.schemaInvalid("body", "注册请求体缺失");
        }
        String platform = whitelist(cmd.platform(), PLATFORMS, "platform",
                "可用 android/ios（M10a Android 先行）");
        String channel = whitelist(cmd.channel(), CHANNELS, "channel", "可用 jpush");
        String token = requireBounded(cmd.token(), "token", TOKEN_MAX);
        String appVersion = cmd.appVersion() == null ? null
                : requireBounded(cmd.appVersion(), "app_version", APP_VERSION_MAX);
        Instant now = Instant.now(clock);
        DeviceTokenEntity saved = deviceTokenStore.findByUserIdAndPlatformAndChannel(userId, platform, channel)
                .map(existing -> existing.overwrite(token, appVersion, now))
                .orElseGet(() -> new DeviceTokenEntity(userId, platform, channel, token, appVersion, now));
        deviceTokenStore.save(saved);
        return toVO(saved);
    }

    private static DeviceTokenVO toVO(DeviceTokenEntity e) {
        return new DeviceTokenVO(e.getId(), e.getPlatform(), e.getChannel(),
                e.getAppVersion(), e.getStatus(), e.getCreatedAt(), e.getUpdatedAt());
    }

    /** 枚举白名单（trim + 小写归一后比对）。 */
    private static String whitelist(String raw, Set<String> allowed, String field, String hint) {
        String value = raw == null ? "" : raw.trim().toLowerCase();
        if (value.isEmpty()) {
            throw NotifyErrors.schemaInvalid(field, "必填字段缺失（" + hint + "）");
        }
        if (!allowed.contains(value)) {
            throw NotifyErrors.schemaInvalid(field, "不支持（" + hint + "）");
        }
        return value;
    }

    private static String requireBounded(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) {
            throw NotifyErrors.schemaInvalid(field, "必填字段缺失");
        }
        String value = raw.trim();
        if (value.length() > max) {
            throw NotifyErrors.schemaInvalid(field, "超长（>" + max + "）");
        }
        return value;
    }
}
