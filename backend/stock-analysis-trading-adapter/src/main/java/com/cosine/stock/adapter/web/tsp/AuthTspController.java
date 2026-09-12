package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.adapter.web.security.SessionAuthenticator;
import com.cosine.stock.app.user.executor.LoginQryExe;
import com.cosine.stock.app.user.executor.UserRegisterCmdExe;
import com.cosine.stock.client.dto.LoginCmd;
import com.cosine.stock.client.dto.RegisterCmd;
import com.cosine.stock.client.dto.UserVO;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TSP 兼容认证端点（票19，api-contract §2.2，原生 JSON 无 COLA 包装）：
 * GET  /api/auth/status   {configured, authenticated}
 * POST /api/auth/setup    体 {password} → {ok:true}（首用户引导）
 *
 * <p>契约桥接口径（ADR-0006 统一认证链；TSP 原生为「单密码 + 服务端会话」模型）：
 * <ul>
 *   <li>configured = 统一用户表非空（存在任一账号即可登录）；</li>
 *   <li>setup {password} = 无账号时的引导：以桥接账号名
 *       （app.auth.tsp-bridge-username，默认 admin）注册统一账号（首用户即 ADMIN）
 *       并建立会话；已有账号时报 400（TSP 语义中重复 setup 亦为错误态）；</li>
 *   <li>login {password} 单密码形态由 workbench AuthController 同一映射分流承接；</li>
 *   <li>logout 复用 workbench POST /api/auth/logout（响应为 COLA 信封，
 *       前端不消费响应体，会话语义一致）；</li>
 *   <li>change-password 已实现（parity 清扫：BCrypt 验旧换新 + 清锁定计数）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthTspController {

    private final UserRepository userRepository;
    private final UserRegisterCmdExe registerCmdExe;
    private final LoginQryExe loginQryExe;
    private final SessionAuthenticator sessionAuthenticator;
    private final String bridgeUsername;
    private final org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.cosine.stock.infrastructure.config.AuthProperties authProperties;

    public AuthTspController(UserRepository userRepository,
                             UserRegisterCmdExe registerCmdExe,
                             LoginQryExe loginQryExe,
                             SessionAuthenticator sessionAuthenticator,
                             @Value("${app.auth.tsp-bridge-username:admin}") String bridgeUsername,
                             org.springframework.security.crypto.password.PasswordEncoder passwordEncoder,
                             org.springframework.jdbc.core.JdbcTemplate jdbc,
                             com.cosine.stock.infrastructure.config.AuthProperties authProperties) {
        this.userRepository = userRepository;
        this.registerCmdExe = registerCmdExe;
        this.loginQryExe = loginQryExe;
        this.sessionAuthenticator = sessionAuthenticator;
        this.bridgeUsername = bridgeUsername;
        this.passwordEncoder = passwordEncoder;
        this.jdbc = jdbc;
        this.authProperties = authProperties;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        boolean configured = userRepository.countBy() > 0;
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        boolean authenticated = authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configured", configured);
        body.put("authenticated", authenticated);
        // 用户体系 v2：注册策略随状态面披露——前端据此渲染/隐藏「注册新账号」入口
        // （CLOSED 不渲染；INVITE 渲染但要求邀请码；OPEN 直开）
        body.put("registration", authProperties.registrationStrategy().name());
        return body;
    }

    @PostMapping("/setup")
    public Map<String, Object> setup(@RequestBody Map<String, Object> body,
                                     HttpServletRequest request, HttpServletResponse response) {
        String password = body == null || body.get("password") == null
                ? "" : String.valueOf(body.get("password"));
        if (password.isBlank()) {
            throw new BizException("AUTH-TSP-001", "password is required");
        }
        if (userRepository.countBy() > 0) {
            throw new BizException("AUTH-TSP-002", "访问密码已设置，请直接登录");
        }
        registerCmdExe.execute(new RegisterCmd(bridgeUsername, password, "TSP Viewer", ""));
        UserVO user = loginQryExe.execute(new LoginCmd(bridgeUsername, password), clientIp(request));
        sessionAuthenticator.establish(user, request, response);
        return Map.of("ok", true);
    }

    /** POST /api/auth/change-password：验旧密码 → BCrypt 换新 + 清锁定计数（parity 清扫）。 */
    @org.springframework.web.bind.annotation.PostMapping("/change-password")
    public Map<String, Object> changePassword(@RequestBody Map<String, Object> body) {
        org.springframework.security.core.Authentication authentication =
                org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof org.springframework.security.authentication.AnonymousAuthenticationToken) {
            throw new BizException("AUTH-TSP-003", "未登录");
        }
        String username = authentication.getName();
        String oldPassword = body == null || body.get("old_password") == null
                ? "" : String.valueOf(body.get("old_password"));
        String newPassword = body == null || body.get("new_password") == null
                ? "" : String.valueOf(body.get("new_password"));
        if (newPassword.isBlank()) {
            throw new BizException("AUTH-TSP-004", "new_password is required");
        }
        var entity = userRepository.findByUsername(username)
                .orElseThrow(() -> new BizException("AUTH-TSP-005", "用户不存在"));
        if (!passwordEncoder.matches(oldPassword, entity.getPasswordHash())) {
            throw new BizException("AUTH-TSP-006", "原密码不正确");
        }
        jdbc.update("UPDATE users SET password_hash = ?, failed_attempts = 0, locked_until = NULL "
                + "WHERE username = ?", passwordEncoder.encode(newPassword), username);
        return Map.of("ok", true);
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded != null ? forwarded.split(",")[0].trim() : request.getRemoteAddr();
    }
}
