package com.cosine.stock.domain.notify;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.NotifyErrors;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票17 AC1：四种渠道类型 config schema 注册表 —— 非法类型被拒（NOTIFY-001）；
 * 缺字段/错类型/未知字段 fail-closed（NOTIFY-002）；敏感字段登记（AC2 前置）。
 */
class ChannelTypeTest {

    @Test
    void fromAcceptsCodeCaseInsensitively() {
        assertThat(ChannelType.from("feishu_webhook")).isEqualTo(ChannelType.FEISHU_WEBHOOK);
        assertThat(ChannelType.from("EMAIL")).isEqualTo(ChannelType.EMAIL);
        assertThat(ChannelType.from(" Generic_Webhook ")).isEqualTo(ChannelType.GENERIC_WEBHOOK);
    }

    @Test
    void fromRejectsUnknownBlankAndNull() {
        assertThatThrownBy(() -> ChannelType.from("sms"))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.CHANNEL_TYPE_INVALID));
        assertThatThrownBy(() -> ChannelType.from("")).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ChannelType.from(null)).isInstanceOf(BizException.class);
    }

    @Test
    void webhookWithoutUrlRejected() {
        for (ChannelType type : new ChannelType[]{
                ChannelType.FEISHU_WEBHOOK, ChannelType.WECOM_WEBHOOK, ChannelType.GENERIC_WEBHOOK}) {
            assertThatThrownBy(() -> type.validate(Map.of()))
                    .isInstanceOfSatisfying(BizException.class,
                            e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.SCHEMA_INVALID))
                    .hasMessageContaining("url");
            assertThatThrownBy(() -> type.validate(Map.of("url", "  ")))
                    .isInstanceOf(BizException.class);
        }
    }

    @Test
    void webhookWithNonHttpUrlRejected() {
        for (String url : new String[]{"ftp://x.example.com/hook", "https:/missing-slash", "example.com/hook"}) {
            assertThatThrownBy(() -> ChannelType.WECOM_WEBHOOK.validate(Map.of("url", url)))
                    .isInstanceOfSatisfying(BizException.class,
                            e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.SCHEMA_INVALID))
                    .hasMessageContaining("http(s)");
        }
        assertThat(ChannelType.WECOM_WEBHOOK.validate(Map.of("url", "http://127.0.0.1:8080/hook")))
                .containsEntry("url", "http://127.0.0.1:8080/hook");
    }

    @Test
    void emailRequiresSmtpFields() {
        assertThatThrownBy(() -> ChannelType.EMAIL.validate(Map.of("smtp_host", "smtp.example.com")))
                .hasMessageContaining("smtp_port");
        assertThatThrownBy(() -> ChannelType.EMAIL.validate(Map.of(
                "smtp_host", "smtp.example.com", "smtp_port", "465")))
                .hasMessageContaining("from");
        assertThatThrownBy(() -> ChannelType.EMAIL.validate(Map.of(
                "smtp_host", "smtp.example.com", "smtp_port", "465", "from", "a@example.com")))
                .hasMessageContaining("to");
    }

    @Test
    void emailRejectsWrongTypesAndBadAddresses() {
        Map<String, String> base = new HashMap<>(Map.of(
                "smtp_host", "smtp.example.com", "from", "bot@example.com", "to", "me@example.com"));
        assertThatThrownBy(() -> ChannelType.EMAIL.validate(with(base, "smtp_port", "not-a-port")))
                .hasMessageContaining("smtp_port");
        assertThatThrownBy(() -> ChannelType.EMAIL.validate(with(base, "smtp_port", "99999")))
                .hasMessageContaining("smtp_port");
        assertThatThrownBy(() -> ChannelType.EMAIL.validate(
                with(with(base, "smtp_port", "465"), "from", "no-at-sign")))
                .hasMessageContaining("from");
        assertThatThrownBy(() -> ChannelType.EMAIL.validate(
                with(with(base, "smtp_port", "465"), "ssl", "maybe")))
                .hasMessageContaining("ssl");
    }

    @Test
    void unknownFieldsRejectedFailClosed() {
        assertThatThrownBy(() -> ChannelType.FEISHU_WEBHOOK.validate(
                Map.of("url", "https://open.feishu.cn/hook/x", "webhook", "extra")))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrCode()).isEqualTo(NotifyErrors.SCHEMA_INVALID))
                .hasMessageContaining("未知字段");
        assertThatThrownBy(() -> ChannelType.WECOM_WEBHOOK.validate(
                Map.of("url", "https://qyapi.weixin.qq.com/hook", "secret", "nope")))
                .hasMessageContaining("未知字段");
    }

    @Test
    void genericWebhookHeaderNameValidatedAndDefaulted() {
        Map<String, String> normalized = ChannelType.GENERIC_WEBHOOK.validate(
                Map.of("url", "https://ops.example.com/hook"));
        assertThat(normalized).containsEntry("header_name", ChannelType.DEFAULT_HEADER_NAME);

        assertThat(ChannelType.GENERIC_WEBHOOK.validate(Map.of(
                "url", "https://ops.example.com/hook", "header_name", "X-Custom-Token")))
                .containsEntry("header_name", "X-Custom-Token");

        assertThatThrownBy(() -> ChannelType.GENERIC_WEBHOOK.validate(Map.of(
                "url", "https://ops.example.com/hook", "header_name", "bad header!")))
                .hasMessageContaining("header_name");
    }

    @Test
    void sensitiveFieldsRegistryPerType() {
        assertThat(ChannelType.FEISHU_WEBHOOK.sensitiveFields()).containsExactly("secret");
        assertThat(ChannelType.WECOM_WEBHOOK.sensitiveFields()).isEmpty();
        assertThat(ChannelType.EMAIL.sensitiveFields()).containsExactly("password");
        assertThat(ChannelType.GENERIC_WEBHOOK.sensitiveFields()).containsExactly("secret");
    }

    @Test
    void validConfigsNormalizeTrimmedValues() {
        Map<String, String> feishu = ChannelType.FEISHU_WEBHOOK.validate(new HashMap<>(Map.of(
                "url", "  https://open.feishu.cn/open-apis/bot/v2/hook/abc  ", "secret", "s3cret")));
        assertThat(feishu).containsEntry("url", "https://open.feishu.cn/open-apis/bot/v2/hook/abc");

        Map<String, String> email = ChannelType.EMAIL.validate(Map.of(
                "smtp_host", " smtp.example.com ", "smtp_port", " 465 ", "from", "bot@example.com",
                "to", "me@example.com", "ssl", "true"));
        assertThat(email).containsEntry("smtp_host", "smtp.example.com")
                .containsEntry("smtp_port", "465");
    }

    @Test
    void oversizedValuesRejected() {
        assertThatThrownBy(() -> ChannelType.WECOM_WEBHOOK.validate(
                Map.of("url", "https://h.example.com/" + "p".repeat(500))))
                .hasMessageContaining("超长");
        assertThatThrownBy(() -> ChannelType.FEISHU_WEBHOOK.validate(with(
                new HashMap<>(Map.of("url", "https://h.example.com/hook")), "secret", "s".repeat(501))))
                .hasMessageContaining("超长");
    }

    private static Map<String, String> with(Map<String, String> base, String key, String value) {
        Map<String, String> copy = new HashMap<>(base);
        copy.put(key, value);
        return copy;
    }
}
