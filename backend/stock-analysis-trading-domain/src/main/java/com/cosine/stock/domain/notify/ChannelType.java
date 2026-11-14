package com.cosine.stock.domain.notify;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.NotifyErrors;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 推送渠道类型（票17）：config schema 注册表 + fail-closed 校验。
 *
 * <p>规则（不合法即拒，不静默修正，AC1）：
 * <ul>
 *   <li>config 只允许本类型登记过的字段（未知字段拒 —— 防拼写错误静默丢配置）；</li>
 *   <li>webhook 类必须给 http(s) url；email 必须给 smtp_host/smtp_port/from/to；</li>
 *   <li>敏感字段（{@link #sensitiveFields}，飞书签名 secret / smtp 密码 / 通用
 *       webhook 头密钥）可选；存在时由应用层抽取加密入 user_secrets，
 *       库内 config 只留 secret_ref（AC2）；</li>
 *   <li>返回归一化后的配置（url 去首尾空白、header_name 缺省回填）。</li>
 * </ul>
 */
public enum ChannelType {

    /** 飞书自定义机器人：url + 可选签名 secret（官方 sign 算法在网关内实现）。 */
    FEISHU_WEBHOOK(
            Set.of("url", "secret"),
            Set.of("secret")) {
        @Override
        public Map<String, String> validate(Map<String, String> config) {
            requireUrl(config);
            return normalized(config);
        }
    },

    /** 企业微信群机器人：url（key 内嵌于 url，无独立 secret 字段）。 */
    WECOM_WEBHOOK(
            Set.of("url"),
            Set.of()) {
        @Override
        public Map<String, String> validate(Map<String, String> config) {
            requireUrl(config);
            return normalized(config);
        }
    },

    /** 通用 webhook：url + 可选自定义头（header_name 默认 X-Notify-Token）+ 头密钥 secret。 */
    GENERIC_WEBHOOK(
            Set.of("url", "header_name", "secret"),
            Set.of("secret")) {
        @Override
        public Map<String, String> validate(Map<String, String> config) {
            requireUrl(config);
            Map<String, String> normalized = normalized(config);
            String header = normalized.getOrDefault("header_name", DEFAULT_HEADER_NAME).trim();
            if (header.isEmpty()) {
                header = DEFAULT_HEADER_NAME;
            }
            if (!header.matches("[A-Za-z0-9-]+")) {
                throw NotifyErrors.schemaInvalid("header_name", "仅允许字母数字与连字符");
            }
            normalized.put("header_name", header);
            return normalized;
        }
    },

    /** 邮件：SMTP 直发（MVP 经可替换网关，见 app/notify/gateway）。 */
    EMAIL(
            Set.of("smtp_host", "smtp_port", "from", "to", "username", "password", "ssl"),
            Set.of("password")) {
        @Override
        public Map<String, String> validate(Map<String, String> config) {
            require(config, "smtp_host");
            String port = require(config, "smtp_port");
            try {
                int parsed = Integer.parseInt(port);
                if (parsed < 1 || parsed > 65535) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                throw NotifyErrors.schemaInvalid("smtp_port", "须为 1-65535 的整数，收到: " + safe(port));
            }
            requireEmail(config, "from");
            requireEmail(config, "to");
            String ssl = config.get("ssl");
            if (ssl != null && !ssl.isBlank() && !ssl.equalsIgnoreCase("true") && !ssl.equalsIgnoreCase("false")) {
                throw NotifyErrors.schemaInvalid("ssl", "须为 true/false");
            }
            return normalized(config);
        }
    },

    /**
     * Web Push（VAPID，票 M9-06，§11.3）：浏览器 Service Worker 推送到手机通知栏。
     * 无 per-channel config（登记空字段集即拒一切配置字段，fail-closed 语义不变）：
     * 订阅密钥材料在 push_subscriptions 表（/api/settings/push/subscribe 存），VAPID
     * 公私钥是部署级配置（app.notify.webpush.*，§9.7 .env 注入），都不随渠道实例走。
     * 投递由 app/notify/gateway 的 web_push 网关按渠道归属用户扇出到其全部订阅设备。
     */
    WEB_PUSH(
            Set.of(),
            Set.of()) {
        @Override
        public Map<String, String> validate(Map<String, String> config) {
            return normalized(config);
        }
    },

    /**
     * Android 厂商通道聚合（M10a 票02，§11.5-2）：枚举占位——国内无 Google 服务，
     * 走厂商通道（华为/小米/OPPO/vivo/荣耀）经聚合推送服务（极光）统一接入。
     * 与 web_push 同形：无 per-channel config（设备 registration id 在 device_tokens
     * 表，POST /api/devices/register 存；服务级 appkey/secret 是部署级配置，M10b 实接
     * 时 §9.7 密钥面注入）。分发 Gateway M10b 实接——未实现前 NotifyDispatchExe
     * 对本类型<b>静默跳过</b>（不产生「无可用网关」失败记录）。
     */
    ANDROID_VENDOR(
            Set.of(),
            Set.of()) {
        @Override
        public Map<String, String> validate(Map<String, String> config) {
            return normalized(config);
        }
    };

    public static final String DEFAULT_HEADER_NAME = "X-Notify-Token";

    private final Set<String> allowedFields;
    private final Set<String> sensitiveFields;

    ChannelType(Set<String> allowedFields, Set<String> sensitiveFields) {
        this.allowedFields = allowedFields;
        this.sensitiveFields = sensitiveFields;
    }

    /** 小写 slug（入库 channel_type 列；API 大小写不敏感）。 */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** 本类型登记过的 config 字段（schema 注册表；未知字段 fail-closed 拒绝）。 */
    public Set<String> allowedFields() {
        return allowedFields;
    }

    /** 敏感字段（须加密入 user_secrets，绝不落 config 明文，AC2）。 */
    public Set<String> sensitiveFields() {
        return sensitiveFields;
    }

    /** schema 校验（fail-closed），返回归一化配置（不含 secret_ref，由应用层补齐）。 */
    public abstract Map<String, String> validate(Map<String, String> config);

    /** 解析渠道类型：null/blank/未知 → NOTIFY-001。 */
    public static ChannelType from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw NotifyErrors.channelTypeInvalid(raw);
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw NotifyErrors.channelTypeInvalid(raw);
        }
    }

    // ---- 校验基元 ----

    static String require(Map<String, String> config, String field) {
        String value = config.get(field);
        if (value == null || value.isBlank()) {
            throw NotifyErrors.schemaInvalid(field, "必填字段缺失");
        }
        return value.trim();
    }

    static void requireEmail(Map<String, String> config, String field) {
        String value = require(config, field);
        if (!value.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
            throw NotifyErrors.schemaInvalid(field, "须为合法邮箱地址: " + safe(value));
        }
    }

    static String requireUrl(Map<String, String> config) {
        String url = require(config, "url");
        if (url.length() > 500) {
            throw NotifyErrors.schemaInvalid("url", "url 超长（>500）");
        }
        if (!url.matches("https?://\\S+")) {
            throw NotifyErrors.schemaInvalid("url", "须为 http(s) 地址");
        }
        return url;
    }

    /** 归一化：去首尾空白 + 拒绝未登记字段 + 值长度上限（防滥用，fail-closed）。 */
    Map<String, String> normalized(Map<String, String> config) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : config.entrySet()) {
            String field = entry.getKey();
            if (!allowedFields.contains(field)) {
                throw NotifyErrors.schemaInvalid(field, "未知字段（该渠道类型允许: "
                        + String.join("/", allowedFields) + "）");
            }
            String value = entry.getValue() == null ? "" : entry.getValue().trim();
            if (value.length() > 500) {
                throw NotifyErrors.schemaInvalid(field, "值超长（>500）");
            }
            if (!value.isEmpty() || !sensitiveFields.contains(field)) {
                out.put(field, value);
            }
        }
        return out;
    }

    private static String safe(String raw) {
        return raw == null ? "null" : raw.replaceAll("[^a-zA-Z0-9.@:_-]", "");
    }
}
