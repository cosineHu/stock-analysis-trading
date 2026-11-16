package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.adapter.web.security.SessionAuthenticator;
import com.cosine.stock.app.user.executor.LoginQryExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.app.user.executor.UserRegisterCmdExe;
import com.cosine.stock.client.dto.LoginCmd;
import com.cosine.stock.client.dto.RegisterCmd;
import com.cosine.stock.client.dto.UserVO;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.security.Principal;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工作台认证端点（COLA Response 风格；TSP 兼容端点族见 adapter.web.tsp）。
 *
 * <p>POST /api/auth/login 按「请求体形态」双模承接（票19，api-contract §2.2 桥接）：
 * <ul>
 *   <li>{username,password} → COLA 形态 SingleResponse&lt;UserVO&gt;（工作台前端）；</li>
 *   <li>{password}（TSP 单密码形态）→ 以桥接账号（app.auth.tsp-bridge-username，默认 admin）
 *       走同一统一登录链（LoginQryExe + 会话），返回 TSP 裸 {ok:true}。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserRegisterCmdExe registerCmdExe;
    private final LoginQryExe loginQryExe;
    private final SessionAuthenticator sessionAuthenticator;
    private final UserContextResolver userContextResolver;
    private final String tspBridgeUsername;

    public AuthController(UserRegisterCmdExe registerCmdExe, LoginQryExe loginQryExe,
                          SessionAuthenticator sessionAuthenticator,
                          UserContextResolver userContextResolver,
                          @Value("${app.auth.tsp-bridge-username:admin}") String tspBridgeUsername) {
        this.registerCmdExe = registerCmdExe;
        this.loginQryExe = loginQryExe;
        this.sessionAuthenticator = sessionAuthenticator;
        this.userContextResolver = userContextResolver;
        this.tspBridgeUsername = tspBridgeUsername;
    }

    @PostMapping("/register")
    public SingleResponse<UserVO> register(@RequestBody RegisterCmd cmd) {
        return SingleResponse.of(registerCmdExe.execute(cmd));
    }

    @PostMapping("/login")
    public Object login(@RequestBody LoginCmd cmd,
                        HttpServletRequest request, HttpServletResponse response) {
        boolean tspPasswordOnly = cmd.username() == null || cmd.username().isBlank();
        LoginCmd effective = tspPasswordOnly
                ? new LoginCmd(tspBridgeUsername, cmd.password())
                : cmd;
        UserVO user = loginQryExe.execute(effective, clientIp(request));
        sessionAuthenticator.establish(user, request, response);
        return tspPasswordOnly
                ? (Object) Map.of("ok", true)
                : SingleResponse.of(user);
    }

    @PostMapping("/logout")
    public SingleResponse<Void> logout(HttpServletRequest request) {
        request.getSession().invalidate();
        SecurityContextHolder.clearContext();
        return SingleResponse.of(null);
    }

    /**
     * 当前用户档案——id/nickname 从用户库回填（此前字面量 null，移动端 MePage
     * 只消费 username/role 才未撞见）；role 仍取会话授予（登录时刻语义）。
     */
    @GetMapping("/me")
    public SingleResponse<UserVO> me(Principal principal) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        String role = authentication.getAuthorities().stream()
                .map(a -> a.getAuthority())
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> a.substring("ROLE_".length()))
                .findFirst()
                .orElse("USER");
        var user = userContextResolver.currentUser();
        return SingleResponse.of(new UserVO(user.getId(), principal.getName(), user.getNickname(), role));
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded != null ? forwarded.split(",")[0].trim() : request.getRemoteAddr();
    }
}
