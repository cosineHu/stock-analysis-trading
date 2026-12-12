package com.cosine.stock.adapter.web.security;

import java.io.IOException;
import java.util.Set;

import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 跨站写防护（M155 对齐上游 255c2e5d4 的「拒非同站写」半边）。本部署 CSRF
 * 关闭 + 会话 cookie 认证，写防护双层：
 * <ol>
 *   <li>会话 cookie SameSite 显式 Lax（{@code WebSecurityConfig#cookieSerializer}，
 *       跨站请求不携会话 cookie——认证自败）；</li>
 *   <li>本 filter：现代浏览器对每个 fetch 都带 {@code Sec-Fetch-Site}，
 *       {@code cross-site} = 第三方页面发起的写请求 → 403 拒绝；
 *       same-origin/same-site/none 放行；<b>无该头</b>的旧客户端与工具链
 *       （curl / vite dev proxy 转发）不干预（上层兜底）。</li>
 * </ol>
 * GET/HEAD/OPTIONS 不拦（跨站读由认证面自守，公共 GET 白名单本就匿名可读）。
 * 错误体直写（{@code errCode}/{@code errMessage}，M96 vendor 兼容形状）——
 * filter 层不走 GlobalExceptionHandler。
 */
public class CrossSiteWriteGuardFilter extends OncePerRequestFilter {

    /** 拒面错误码。 */
    public static final String ERR_CODE = "SEC-403";

    private static final Set<String> MUTATING = Set.of("POST", "PUT", "DELETE", "PATCH");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (MUTATING.contains(request.getMethod().toUpperCase())
                && "cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"errCode\":\"" + ERR_CODE
                    + "\",\"errMessage\":\"跨站写请求被拒绝（Sec-Fetch-Site: cross-site）\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
