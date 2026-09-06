package com.cosine.stock.infrastructure.storage.user;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * 用户账号（users 表，§9.2）。密码仅存 BCrypt 哈希；锁定状态承载登录失败锁定策略。
 */
@Table("users")
public class UserEntity {

    @Id
    private Long id;

    private String username;

    private String passwordHash;

    private String nickname;

    private String role;

    private String status;

    private Integer failedAttempts;

    private Instant lockedUntil;

    private Instant createdAt;

    public UserEntity(String username, String passwordHash, String nickname, String role) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.nickname = nickname;
        this.role = role;
        this.status = "ACTIVE";
        this.failedAttempts = 0;
        this.createdAt = Instant.now();
    }

    @PersistenceCreator
    UserEntity(Long id, String username, String passwordHash, String nickname, String role,
               String status, Integer failedAttempts, Instant lockedUntil, Instant createdAt) {
        this.id = id;
        this.username = username;
        this.passwordHash = passwordHash;
        this.nickname = nickname;
        this.role = role;
        this.status = status;
        this.failedAttempts = failedAttempts;
        this.lockedUntil = lockedUntil;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public String getNickname() {
        return nickname;
    }

    public String getRole() {
        return role;
    }

    public String getStatus() {
        return status;
    }

    public Integer getFailedAttempts() {
        return failedAttempts;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    /** 登录成功：清零失败计数与锁定。 */
    public void onLoginSuccess() {
        this.failedAttempts = 0;
        this.lockedUntil = null;
    }

    /** 登录失败：累计计数，达到阈值时锁定到 {@code lockUntil}。 */
    public void onLoginFailure(int maxAttempts, Instant lockUntil) {
        this.failedAttempts = this.failedAttempts == null ? 1 : this.failedAttempts + 1;
        if (this.failedAttempts >= maxAttempts) {
            this.lockedUntil = lockUntil;
        }
    }

    public boolean isLocked(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }
}
