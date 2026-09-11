package com.cosine.stock.adapter.web.security;

import com.cosine.stock.infrastructure.security.AccessTokenCodec;
import com.cosine.stock.infrastructure.storage.auth.AuthTokenEntity;
import com.cosine.stock.infrastructure.storage.auth.AuthTokenStore;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Bearer access token 过滤链（M10a 票01，§11.5）：{@code Authorization: Bearer <JWT>}
 * → 验签（HS256）→ auth_tokens 行 ACTIVE 核对（吊销即刻断，不等 30min 自然过期）→
 * user_id 经 UserRepository 装配 SecurityContext（principal=username、ROLE_*——与
 * SessionAuthenticator 装配形态一致，{@code UserContextResolver}/端点零改动双通道可达）。
 * 与 cookie session 并存：无 Bearer 头不干预；Bearer 不合法静默不装配（受保护端点由
 * {@code anyRequest().authenticated()} 收口 401，permitAll 端点不受污染）。
 *
 * <p>以普通对象装配进 Security 过滤链（{@code UsernamePasswordAuthenticationFilter}
 * 之前）——<b>不注册为 bean</b>，避免 Boot 又将其自动挂到 servlet 全局链导致双跑。
 * last_seen 逐请求触碰（设备活跃度观测）；JWT/行/用户任何异常一律按未认证继续，
 * 不泄露失败原因。
 */
public class BearerTokenFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final AccessTokenCodec accessTokenCodec;
    private final AuthTokenStore tokenStore;
    private final UserRepository userRepository;
    private final Clock clock;

    public BearerTokenFilter(AccessTokenCodec accessTokenCodec, AuthTokenStore tokenStore,
                             UserRepository userRepository, Clock clock) {
        this.accessTokenCodec = accessTokenCodec;
        this.tokenStore = tokenStore;
        this.userRepository = userRepository;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            try {
                authenticate(header.substring(BEARER_PREFIX.length()).trim());
            } catch (RuntimeException e) {
                // 任何装配异常按未认证继续（401 面由授权规则收口；不泄露原因）
                SecurityContextHolder.clearContext();
            }
        }
        filterChain.doFilter(request, response);
    }

    private void authenticate(String rawToken) {
        AccessTokenCodec.DecodedAccessToken decoded = accessTokenCodec.verify(rawToken).orElse(null);
        if (decoded == null) {
            return;
        }
        AuthTokenEntity row = tokenStore.findByUserIdAndDeviceId(decoded.userId(), decoded.deviceId())
                .filter(e -> AuthTokenEntity.STATUS_ACTIVE.equals(e.getStatus()))
                .orElse(null);
        if (row == null) {
            return;   // 未知设备 / 已吊销 / 已轮换残留 → 未认证
        }
        var user = userRepository.findById(decoded.userId()).orElse(null);
        if (user == null || !"ACTIVE".equals(user.getStatus())) {
            return;
        }
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                user.getUsername(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole())));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        tokenStore.save(row.touch(Instant.now(clock)));
    }
}
