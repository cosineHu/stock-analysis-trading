package com.cosine.stock.app.notify.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.notify.gateway.NotifyGateway;
import com.cosine.stock.app.setting.executor.UserSecretCmdExe;
import com.cosine.stock.client.dto.NotifyChannelCmd;
import com.cosine.stock.client.dto.NotifyChannelVO;
import com.cosine.stock.client.exception.NotifyErrors;
import com.cosine.stock.domain.notify.ChannelType;
import com.cosine.stock.domain.notify.EventType;
import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.notify.NotificationRouteStore;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票17 AC1/AC2/AC3 单元面：config 解析 fail-closed；敏感子集抽取为整体 JSON secret
 * （notify-channel:{id}），config 只留 secret_ref；测试消息经网关直投、失败 ok=false
 * （可替换网关接缝 —— 记录型假实现验证）。
 */
class NotifyChannelCmdExeTest {

    static class RecordingGateway implements NotifyGateway {
        final List<NotifyGateway.Delivery> deliveries = new ArrayList<>();
        boolean fail = false;

        @Override
        public Set<ChannelType> supports() {
            return Set.of(ChannelType.FEISHU_WEBHOOK, ChannelType.WECOM_WEBHOOK,
                    ChannelType.EMAIL, ChannelType.GENERIC_WEBHOOK);
        }

        @Override
        public NotifyGateway.SendResult send(NotifyGateway.Delivery delivery) {
            deliveries.add(delivery);
            return fail ? new NotifyGateway.SendResult(false, "HTTP 500", 1)
                    : new NotifyGateway.SendResult(true, null, 2);
        }
    }

    static UserSecretCmdExe realSecretExe(NotifyTestStores.Secrets store) {
        byte[] master = new byte[32];
        for (int i = 0; i < 32; i++) {
            master[i] = (byte) i;
        }
        return new UserSecretCmdExe(store, new SecretCrypto(
                Base64.getEncoder().encodeToString(master)), new NotifyTestStores.AuditLogs());
    }

    static NotifyChannelCmdExe exe(NotifyTestStores.Channels channels,
                                   UserSecretCmdExe secrets, RecordingGateway gateway) {
        return exe(channels, secrets, gateway, new NotifyTestStores.Routes());
    }

    static NotifyChannelCmdExe exe(NotifyTestStores.Channels channels, UserSecretCmdExe secrets,
                                   RecordingGateway gateway, NotifyTestStores.Routes routes) {
        return new NotifyChannelCmdExe(channels, secrets, secrets, new NotifyTestStores.AuditLogs(),
                routes, List.of(gateway));
    }

    // ---- parse（AC1 schema fail-closed） ----

    @Test
    void parseExtractsSensitiveSubsetAndStripsPlaintext() {
        NotifyChannelCmdExe.Parsed parsed = NotifyChannelCmdExe.parse(new NotifyChannelCmd(
                "feishu-main", "feishu_webhook",
                Map.of("url", "https://open.feishu.cn/hook/abc", "secret", "s3cret"), true));
        assertThat(parsed.type()).isEqualTo(ChannelType.FEISHU_WEBHOOK);
        assertThat(parsed.nonSensitive()).containsEntry("url", "https://open.feishu.cn/hook/abc")
                .doesNotContainKey("secret");
        assertThat(parsed.sensitiveJson()).isEqualTo("{\"secret\":\"s3cret\"}");
    }

    @Test
    void parseRejectsBadTypeMissingAndWrongTypedFields() {
        assertThatThrownBy(() -> NotifyChannelCmdExe.parse(new NotifyChannelCmd(
                "x", "sms", Map.of(), true)))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.CHANNEL_TYPE_INVALID));
        assertThatThrownBy(() -> NotifyChannelCmdExe.parse(new NotifyChannelCmd(
                "x", "wecom_webhook", Map.of("secret", "no-url"), true)))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.SCHEMA_INVALID));
        assertThatThrownBy(() -> NotifyChannelCmdExe.parse(new NotifyChannelCmd(
                "x", "email",
                Map.of("smtp_host", "s", "smtp_port", "465", "from", "a@b.c",
                        "to", Map.of("nested", 1)), true)))
                .hasMessageContaining("to");
        assertThatThrownBy(() -> NotifyChannelCmdExe.parse(new NotifyChannelCmd(
                "x", "email", Map.of("to", List.of("nested")), true)))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.SCHEMA_INVALID));
        assertThatThrownBy(() -> NotifyChannelCmdExe.parse(new NotifyChannelCmd(
                " ", "email", Map.of("smtp_host", "s"), true)))
                .hasMessageContaining("name");
    }

    // ---- create / update / delete（AC2 secret_ref 模型） ----

    @Test
    void createStoresEncryptedSecretAndConfigCarriesOnlyRef() {
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        NotifyTestStores.Secrets secretStore = new NotifyTestStores.Secrets();
        NotifyChannelCmdExe executor = exe(channels, realSecretExe(secretStore), new RecordingGateway());

        NotifyChannelVO vo = executor.create(7L, new NotifyChannelCmd(
                "feishu-main", "feishu_webhook",
                Map.of("url", "https://open.feishu.cn/hook/abc", "secret", "s3cret-value"), true));

        assertThat(vo.id()).isPositive();
        assertThat(vo.hasSecret()).isTrue();
        assertThat(vo.config()).contains("secret_ref", "notify-channel:" + vo.id())
                .doesNotContain("s3cret-value");   // AC2：配置无明文
        // user_secrets 中是密文且不含明文
        var stored = secretStore.findByUserIdAndProvider(7L, "notify-channel:" + vo.id()).orElseThrow();
        assertThat(new String(stored.getCiphertext())).doesNotContain("s3cret-value");
        // 渠道行内 config 同样无明文
        assertThat(channels.findById(vo.id()).orElseThrow().getConfig()).doesNotContain("s3cret-value");
    }

    @Test
    void duplicateNameRejectedAndDeleteCleansSecret() {
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        NotifyTestStores.Secrets secretStore = new NotifyTestStores.Secrets();
        NotifyChannelCmdExe executor = exe(channels, realSecretExe(secretStore), new RecordingGateway());

        NotifyChannelVO vo = executor.create(7L, new NotifyChannelCmd(
                "dup", "wecom_webhook", Map.of("url", "https://qyapi.weixin.qq.com/hook"), true));
        assertThatThrownBy(() -> executor.create(7L, new NotifyChannelCmd(
                "dup", "wecom_webhook", Map.of("url", "https://qyapi.weixin.qq.com/other"), true)))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.NAME_TAKEN));

        executor.delete(7L, vo.id());
        assertThat(channels.findById(vo.id())).isEmpty();
        assertThat(secretStore.findByUserIdAndProvider(7L, "notify-channel:" + vo.id())).isEmpty();
    }

    @Test
    void updateWithoutSecretKeepsExistingReference() {
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        NotifyTestStores.Secrets secretStore = new NotifyTestStores.Secrets();
        NotifyChannelCmdExe executor = exe(channels, realSecretExe(secretStore), new RecordingGateway());

        NotifyChannelVO vo = executor.create(7L, new NotifyChannelCmd(
                "feishu-main", "feishu_webhook",
                Map.of("url", "https://open.feishu.cn/hook/abc", "secret", "s3cret-value"), true));
        NotifyChannelVO updated = executor.update(7L, vo.id(), new NotifyChannelCmd(
                "feishu-renamed", "feishu_webhook",
                Map.of("url", "https://open.feishu.cn/hook/xyz"), false));
        assertThat(updated.name()).isEqualTo("feishu-renamed");
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.hasSecret()).isTrue();   // 敏感空值 = 保留原密钥
        assertThat(secretStore.findByUserIdAndProvider(7L, "notify-channel:" + vo.id())).isPresent();
    }

    // ---- testSend（AC3 可替换网关接缝） ----

    @Test
    void testSendResolvesSecretAndDeliversViaGateway() {
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        NotifyTestStores.Secrets secretStore = new NotifyTestStores.Secrets();
        RecordingGateway gateway = new RecordingGateway();
        NotifyChannelCmdExe executor = exe(channels, realSecretExe(secretStore), gateway);

        NotifyChannelVO vo = executor.create(7L, new NotifyChannelCmd(
                "feishu-main", "feishu_webhook",
                Map.of("url", "https://open.feishu.cn/hook/abc", "secret", "s3cret-value"), true));

        NotifyChannelCmdExe.TestResult result = executor.testSend(7L, vo.id());
        assertThat(result.ok()).isTrue();
        assertThat(gateway.deliveries).hasSize(1);
        NotifyGateway.Delivery delivery = gateway.deliveries.get(0);
        assertThat(delivery.eventType()).isEqualTo(EventType.TEST);
        assertThat(delivery.channelType()).isEqualTo(ChannelType.FEISHU_WEBHOOK);
        assertThat(delivery.secret()).isEqualTo("s3cret-value");
        assertThat(delivery.config().get("url")).isEqualTo("https://open.feishu.cn/hook/abc");

        // 网关失败 → ok=false（不向客户端抛 500）
        gateway.fail = true;
        NotifyChannelCmdExe.TestResult failed = executor.testSend(7L, vo.id());
        assertThat(failed.ok()).isFalse();
        assertThat(failed.error()).contains("500");
    }

    @Test
    void testSendOnForeignChannelRejected() {
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        NotifyChannelCmdExe executor = exe(channels, realSecretExe(new NotifyTestStores.Secrets()),
                new RecordingGateway());
        NotifyChannelVO vo = executor.create(7L, new NotifyChannelCmd(
                "mine", "wecom_webhook", Map.of("url", "https://qyapi.weixin.qq.com/hook"), true));

        assertThatThrownBy(() -> executor.testSend(9L, vo.id()))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.CHANNEL_NOT_FOUND));
    }

    // ---- 删渠道的路由引用清理（M111） ----

    /**
     * M111：删渠道必须把它从本人路由里摘掉，并把摘空的整行删掉。
     *
     * <p>为什么不是「留着以后再说」：路由 PUT 侧 fail-closed 拒绝空渠道集合
     * （NOTIFY-006），留一行 `channel_ids = []` 等于给用户留一条**看得见、发不出、
     * 也存不回**的死配置——他只能自己发现并删掉，或者干脆再也改不动这条事件。
     */
    @Test
    void deleteChannelStripsItFromOwnRoutesAndDropsEmptiedRows() {
        NotifyTestStores.Channels channels = new NotifyTestStores.Channels();
        NotifyTestStores.Routes routes = new NotifyTestStores.Routes();
        NotifyChannelCmdExe executor = exe(channels, realSecretExe(new NotifyTestStores.Secrets()),
                new RecordingGateway(), routes);

        NotifyChannelVO keep = executor.create(7L, new NotifyChannelCmd(
                "keep", "wecom_webhook", Map.of("url", "https://qyapi.weixin.qq.com/hook-keep"), true));
        NotifyChannelVO doomed = executor.create(7L, new NotifyChannelCmd(
                "doomed", "wecom_webhook", Map.of("url", "https://qyapi.weixin.qq.com/hook-doomed"), true));

        routes.put(route(7L, "SYSTEM", keep.id(), doomed.id()));      // 两个渠道 → 摘一个留一个
        routes.put(route(7L, "MONITOR_HIT", doomed.id()));            // 只这一个 → 整行删除
        routes.put(route(9L, "SYSTEM", doomed.id()));                 // 他人路由 → 不得被动

        executor.delete(7L, doomed.id());

        assertThat(routes.find(7L, "SYSTEM").orElseThrow().channelIds()).containsExactly(keep.id());
        assertThat(routes.find(7L, "MONITOR_HIT")).isEmpty();
        assertThat(routes.hasEmptyShell(7L)).isFalse();               // 关键：不留空壳
        assertThat(routes.find(9L, "SYSTEM").orElseThrow().channelIds())
                .containsExactly(doomed.id());                        // 跨用户隔离
    }

    static NotificationRouteStore.NotifyRoute route(long userId, String eventType, long... channelIds) {
        return new NotificationRouteStore.NotifyRoute(userId, eventType, channelIds, 0, null, null, true, null);
    }
}
