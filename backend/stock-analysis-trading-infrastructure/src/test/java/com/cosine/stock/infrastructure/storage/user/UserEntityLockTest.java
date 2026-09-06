package com.cosine.stock.infrastructure.storage.user;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 登录失败锁定语义（票06 AC4：锁定期内正确密码也被拒、M 分钟后过期）。
 */
class UserEntityLockTest {

    static final Instant T0 = Instant.parse("2026-09-04T02:00:00Z");

    @Test
    void locksAfterThresholdFailures() {
        UserEntity user = new UserEntity("bob", "hash", null, "USER");

        user.onLoginFailure(5, T0.plusSeconds(900));
        assertThat(user.getFailedAttempts()).isEqualTo(1);
        assertThat(user.isLocked(T0.plusSeconds(60))).isFalse();

        for (int i = 0; i < 4; i++) {
            user.onLoginFailure(5, T0.plusSeconds(900));
        }
        assertThat(user.getFailedAttempts()).isEqualTo(5);
        assertThat(user.isLocked(T0.plusSeconds(60))).isTrue();     // 锁定期内
    }

    @Test
    void lockExpiresAfterConfiguredMinutes() {
        UserEntity user = new UserEntity("bob", "hash", null, "USER");
        for (int i = 0; i < 5; i++) {
            user.onLoginFailure(5, T0.plusSeconds(900));            // 锁到 T0+15min
        }
        assertThat(user.isLocked(T0.plusSeconds(899))).isTrue();
        assertThat(user.isLocked(T0.plusSeconds(901))).isFalse();   // M 分钟后过期
    }

    @Test
    void successfulLoginResetsLockState() {
        UserEntity user = new UserEntity("bob", "hash", null, "USER");
        for (int i = 0; i < 5; i++) {
            user.onLoginFailure(5, T0.plusSeconds(900));
        }
        user.onLoginSuccess();
        assertThat(user.isLocked(T0)).isFalse();
        assertThat(user.getFailedAttempts()).isZero();
        assertThat(user.getLockedUntil()).isNull();
    }
}
