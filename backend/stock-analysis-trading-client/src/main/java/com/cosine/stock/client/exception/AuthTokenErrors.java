package com.cosine.stock.client.exception;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.util.SafeEcho;

/**
 * App 端 token 认证域错误码（M10a 票01，§11.5；与 {@link AuthErrors} 同风格）。
 *
 * <p>HTTP 面经 {@link ErrorHttpStatus} 登记：AUTH-TOKEN-001/04 → 401、
 * AUTH-TOKEN-02 → 400（未登记码缺省 400 的全局口径对 token 域不适用，全部显式登记）。
 * token 登录的凭证错误不落本域——复用既有统一登录链语义
 * （{@link AuthErrors#CREDENTIALS_INVALID} AUTH-004 → 401，不区分「用户不存在/密码错」）。
 */
public final class AuthTokenErrors {

    /** token 登录被拒（账号不存在/已禁用——凭证错走 AUTH-004）。 */
    public static final String LOGIN_INVALID = "AUTH-TOKEN-001";
    /** 请求体形状不合法（缺 device_id / refresh_token、超长等，fail-closed）。 */
    public static final String SCHEMA_INVALID = "AUTH-TOKEN-02";
    /** refresh 凭据无效：不匹配 / 非 ACTIVE（ROTATED=已轮换重放 / REVOKED=已吊销）/ 未知设备。 */
    public static final String REFRESH_INVALID = "AUTH-TOKEN-04";

    private AuthTokenErrors() {
    }

    public static BizException loginInvalid() {
        return new BizException(LOGIN_INVALID, "token 登录被拒（账号不可用）");
    }

    public static BizException schemaInvalid(String field, String reason) {
        return new BizException(SCHEMA_INVALID, "token 认证请求不合法 [" + field + "]: " + reason);
    }

    /** 统一「refresh 无效」面：不区分失配/轮换重放/已吊销（不泄露设备凭据状态）。 */
    public static BizException refreshInvalid() {
        return new BizException(REFRESH_INVALID, "refresh token 无效或已失效");
    }

    /** 错误回显净化（票03 口径——单点 SafeEcho.sanitize）。 */
    public static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }
}
