package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.LoginQryExe;
import com.cosine.stock.app.user.executor.UserRegisterCmdExe;
import com.cosine.stock.client.dto.LoginCmd;
import com.cosine.stock.client.dto.RegisterCmd;
import com.cosine.stock.client.dto.UserVO;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;

/**
 * 工作台认证端点（COLA Response 风格；TSP 兼容端点族见 adapter.web.tsp）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserRegisterCmdExe registerCmdExe;
    private final LoginQryExe loginQryExe;
    private final SecurityContextRepository securityContextRepository;

    public AuthController(UserRegisterCmdExe registerCmdExe, LoginQryExe loginQryExe,
                          SecurityContextRepository securityContextRepository) {
        this.registerCmdExe = registerCmdExe;
        this.loginQryExe = loginQryExe;
        this.securityContextRepository = securityContextRepository;
    }

    @PostMapping("/register")
    public SingleResponse<UserVO> register(@RequestBody RegisterCmd cmd) {
        return SingleResponse.of(registerCmdExe.execute(cmd));
    }

    @PostMapping("/login")
    public SingleResponse<UserVO> login(@RequestBody LoginCmd cmd,
                                        HttpServletRequest request, HttpServletResponse response) {
        UserVO user = loginQryExe.execute(cmd, clientIp(request));
        Authentication authentication = new UsernamePasswordAuthenticationToken(
                user.username(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + user.role())));
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);
        return SingleResponse.of(user);
    }

    @PostMapping("/logout")
    public SingleResponse<Void> logout(HttpServletRequest request) {
        request.getSession().invalidate();
        SecurityContextHolder.clearContext();
        return SingleResponse.of(null);
    }

    @GetMapping("/me")
    public SingleResponse<UserVO> me(Principal principal) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String role = authentication.getAuthorities().stream()
                .map(a -> a.getAuthority())
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> a.substring("ROLE_".length()))
                .findFirst()
                .orElse("USER");
        return SingleResponse.of(new UserVO(null, principal.getName(), null, role));
    }

    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded != null ? forwarded.split(",")[0].trim() : request.getRemoteAddr();
    }
}
