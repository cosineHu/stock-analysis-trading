package com.cosine.stock.infrastructure.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 注册与登录锁定策略（§9.2：注册策略可配；连续失败锁定 N 次锁 M 分钟）。
 */
@ConfigurationProperties(prefix = "app.auth")
public record AuthProperties(
        /** 注册策略：OPEN / INVITE / CLOSED */
        RegistrationStrategy registrationStrategy,
        String inviteCode,
        int maxFailedAttempts,
        int lockMinutes) {

    public enum RegistrationStrategy {
        OPEN, INVITE, CLOSED
    }

    public AuthProperties {
        if (registrationStrategy == null) {
            registrationStrategy = RegistrationStrategy.OPEN;
        }
        if (inviteCode == null) {
            inviteCode = "";
        }
    }

    public static AuthProperties defaults() {
        return new AuthProperties(RegistrationStrategy.OPEN, "", 5, 15);
    }
}
