package com.cosine.stock.adapter.web.workbench;

import com.cosine.stock.app.user.executor.AuthTokenExe;
import com.cosine.stock.app.user.executor.LoginQryExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.dto.AuthDeviceVO;
import com.cosine.stock.client.dto.LoginCmd;
import com.cosine.stock.client.dto.TokenLoginCmd;
import com.cosine.stock.client.dto.TokenPairVO;
import com.cosine.stock.client.dto.TokenRefreshCmd;
import com.cosine.stock.client.dto.TokenRevokeCmd;
import com.cosine.stock.client.exception.AuthTokenErrors;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * App 端 token 认证端点（M10a 票01，§11.5-1；响应为裸对象——移动端直读字段，
 * 错误面经 GlobalExceptionHandler 的 COLA 错误体）：
 * <ul>
 *   <li>POST /api/auth/token/login：用户名密码 + 设备标识 → 走既有统一登录链
 *       （{@link LoginQryExe}，失败锁定/AUTH-004 语义原样复用）→ token pair；</li>
 *   <li>POST /api/auth/token/refresh：轮换（旧 refresh 立即失配 = 防重放）；</li>
 *   <li>POST /api/auth/token/revoke：吊销单设备（带 device_id）或全部（空体），Bearer；</li>
 *   <li>GET  /api/auth/token/devices：设备清单，Bearer。</li>
 * </ul>
 * refresh 原文/凭证 hash 绝不入日志与响应留证（§9.4）。
 */
@RestController
@RequestMapping("/api/auth/token")
public class AuthTokenController {

    private final LoginQryExe loginQryExe;
    private final AuthTokenExe authTokenExe;
    private final UserContextResolver userContextResolver;

    public AuthTokenController(LoginQryExe loginQryExe, AuthTokenExe authTokenExe,
                               UserContextResolver userContextResolver) {
        this.loginQryExe = loginQryExe;
        this.authTokenExe = authTokenExe;
        this.userContextResolver = userContextResolver;
    }

    @PostMapping("/login")
    public TokenPairVO login(@RequestBody TokenLoginCmd cmd, HttpServletRequest request) {
        if (cmd == null) {
            throw AuthTokenErrors.schemaInvalid("body", "请求体缺失");
        }
        // 复用统一登录链（锁定/审计/不区分用户不存在与密码错的 AUTH-004 面原样）
        var user = loginQryExe.execute(new LoginCmd(cmd.username(), cmd.password()), clientIp(request));
        return authTokenExe.login(user.id(), cmd.deviceId(), cmd.deviceName());
    }

    @PostMapping("/refresh")
    public TokenPairVO refresh(@RequestBody TokenRefreshCmd cmd) {
        if (cmd == null) {
            throw AuthTokenErrors.schemaInvalid("body", "请求体缺失");
        }
        return authTokenExe.refresh(cmd.deviceId(), cmd.refreshToken());
    }

    /** 吊销：带 device_id 单设备，空体/缺 device_id 全部（归属取 Bearer 认证主体）。 */
    @PostMapping("/revoke")
    public Map<String, Object> revoke(@RequestBody(required = false) TokenRevokeCmd cmd) {
        String deviceId = cmd == null ? null : cmd.deviceId();
        int revoked = authTokenExe.revoke(userContextResolver.currentUserId(), deviceId);
        return Map.of("revoked", revoked);
    }

    @GetMapping("/devices")
    public List<AuthDeviceVO> devices() {
        return authTokenExe.devices(userContextResolver.currentUserId());
    }

    /** 与统一登录链同源（AuthController.clientIp）：X-Forwarded-For 优先。 */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded != null ? forwarded.split(",")[0].trim() : request.getRemoteAddr();
    }
}
