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
 *   <li>change-password 未实现（M1 点亮非必需，偏差已记录）。</li>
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

    public AuthTspController(UserRepository userRepository,
                             UserRegisterCmdExe registerCmdExe,
                             LoginQryExe loginQryExe,
                             SessionAuthenticator sessionAuthenticator,
                             @Value("${app.auth.tsp-bridge-username:admin}") String bridgeUsername) {
        this.userRepository = userRepository;
        this.registerCmdExe = registerCmdExe;
        this.loginQryExe = loginQryExe;
        this.sessionAuthenticator = sessionAuthenticator;
        this.bridgeUsername = bridgeUsername;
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

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded != null ? forwarded.split(",")[0].trim() : request.getRemoteAddr();
    }
}
