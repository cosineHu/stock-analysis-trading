package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;

/**
 * 认证域错误码（§9.x ErrorCode 雏形；随端点增多演进为枚举表）。
 */
public final class AuthErrors {

    public static final String REGISTRATION_CLOSED = "AUTH-001";
    public static final String INVITE_CODE_INVALID = "AUTH-002";
    public static final String USERNAME_TAKEN = "AUTH-003";
    public static final String CREDENTIALS_INVALID = "AUTH-004";
    public static final String ACCOUNT_LOCKED = "AUTH-005";

    private AuthErrors() {
    }

    public static BizException registrationClosed() {
        return new BizException(REGISTRATION_CLOSED, "注册当前已关闭");
    }

    public static BizException inviteCodeInvalid() {
        return new BizException(INVITE_CODE_INVALID, "邀请码无效");
    }

    public static BizException usernameTaken(String username) {
        return new BizException(USERNAME_TAKEN, "用户名已被占用: " + username);
    }

    public static BizException credentialsInvalid() {
        return new BizException(CREDENTIALS_INVALID, "用户名或密码错误");
    }

    public static BizException accountLocked() {
        return new BizException(ACCOUNT_LOCKED, "账号已锁定，请稍后再试");
    }
}
