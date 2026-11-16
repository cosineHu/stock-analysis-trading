package com.cosine.stock.adapter.web.security;

import com.cosine.stock.infrastructure.storage.user.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 会话主体验活（GUI 漂移场景实证，checkpoint 补记·三十八）：安全链从 session 恢复的
 * Authentication 只含 username 字符串，盲信不查库——用户被删后旧会话仍「已认证」，
 * 业务层（{@code UserContextResolver.currentUser()} 查库）才炸 500：前端裸错误
 * toast、登出按钮无响应、登录页被 redirect 劫走，用户锁死损坏态。
 *
 * <p>本过滤器把「主体验证通过但用户已不存在 / 已 DISABLED」统一降级为未认证
 * （clearContext → {@code anyRequest().authenticated()} 收口 401 → 前端全局登录
 * 跳转，api-contract 401 契约语义）；自愈路径 = 重新登录覆盖 cookie。
 *
 * <p>干预范围 = session 形态认证（principal=username 字符串）且无 Bearer 头：
 * BearerTokenFilter 装配的认证自身已查库验活（本仓两形态 principal 同为 String，
 * 无法从 token 区分来源——按「有无 Authorization 头」判别）。匿名 token 显式排除
 * （{@code isAuthenticated()} 恒 true，{@code UserContextResolver} 同款先例）。
 * 每请求一次 {@code findByUsername} 主键索引查询，permitAll 端点同样受益
 * （漂移会话访问登录页也被纠正，杜绝「登录页被劫走」）。
 *
 * <p>与 BearerTokenFilter 同款：普通对象装配进 Security 链（<b>不注册为 bean</b>，
 * 避免 servlet 全局链双跑），置于 BearerTokenFilter 之前（先验活旧 session 认证，
 * 再让 Bearer 覆盖）。
 */
public class SessionPrincipalFilter extends OncePerRequestFilter {

    private final UserRepository userRepository;

    public SessionPrincipalFilter(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)
                && request.getHeader("Authorization") == null) {
            boolean alive = authentication.getName() != null
                    && userRepository.findByUsername(authentication.getName())
                            .map(u -> "ACTIVE".equals(u.getStatus()))
                            .orElse(false);
            if (!alive) {
                // 主体验活失败：降级未认证，授权层统一 401（不泄露原因）
                SecurityContextHolder.clearContext();
            }
        }
        filterChain.doFilter(request, response);
    }
}
