package com.cosine.stock.adapter.web.security;

import com.cosine.stock.infrastructure.security.AccessTokenCodec;
import com.cosine.stock.infrastructure.storage.auth.AuthTokenStore;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import java.time.Clock;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * Web 安全过滤链（ADR-0006：统一登录体系；TSP 兼容端点同样走本链，
 * 仅放行注册与登录）。会话由 Redis 承载（spring-session-data-redis）。
 * 未认证统一 401（api-contract：前端 401 → 全局登录跳转）。
 *
 * <p>M10a 票01（§11.5）增量：Bearer token 过滤链并入本链（{@link BearerTokenFilter}
 * 置于 {@code UsernamePasswordAuthenticationFilter} 之前，与 cookie session 并存，
 * 既有规则语义零改动）；min-version 与 token login/refresh 免认证（App 首登前置面）。
 */
@Configuration
@EnableWebSecurity
public class WebSecurityConfig {

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    /**
     * 跨站写拒面（M155 防护②，上游 255c2e5d4 同风险面对应）：非 bean + 注册
     * 限序——先于安全链（-100），不双跑。防护① = 会话 cookie SameSite 显式
     * Lax（组合根 {@code SessionCookieConfig}——spring-session 依赖只在 start）。
     */
    @Bean
    public FilterRegistrationBean<CrossSiteWriteGuardFilter> crossSiteWriteGuard() {
        FilterRegistrationBean<CrossSiteWriteGuardFilter> reg =
                new FilterRegistrationBean<>(new CrossSiteWriteGuardFilter());
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return reg;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, AccessTokenCodec accessTokenCodec,
                                                   AuthTokenStore authTokenStore,
                                                   UserRepository userRepository, Clock clock) throws Exception {
        http.csrf(csrf -> csrf.disable())          // 纯 JSON API + 会话认证
            // M10a 票01：Bearer JWT 过滤链（App 端双通道；非 bean 避免 servlet 全局链双跑）
            .addFilterBefore(new BearerTokenFilter(accessTokenCodec, authTokenStore, userRepository, clock),
                    UsernamePasswordAuthenticationFilter.class)
            // 会话主体验活（补记·三十八）：用户被删/禁用后旧 session 统一降级 401，
            // 杜绝「登出无响应 + 登录页被劫走」的损坏态锁死
            .addFilterBefore(new SessionPrincipalFilter(userRepository),
                    UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                    .requestMatchers("/api/auth/register", "/api/auth/login", "/api/auth/setup",
                            "/api/auth/status", "/health",
                            "/api/auth/token/login", "/api/auth/token/refresh").permitAll()
                    // M10a 票02：版本协商免认证（App 启动期无凭据即可协商）
                    .requestMatchers("/api/app/min-version").permitAll()
                    // 移动端 PWA 静态壳（票 08 顺路修复）：壳/SW/图标无敏感数据，
                    // 登录页本身就需要壳；数据面仍全部经 /api/** 认证。
                    // M34：/m 与 /m/ 必须逐字列出——Spring 6 PathPattern 尾斜杠
                    // 敏感，/m/** 不匹配 /m/（生产活体撞出：输 /m/ 得 401）
                    // M35：/error 一并放行——匿名公共面（/m/**）404 走 ERROR
                    // dispatch 会过 security 链，不放行则深链 fallback 被拦成
                    // 401；错误 JSON（timestamp/status/path）无敏感数据
                    .requestMatchers("/m", "/m/", "/m/**", "/error").permitAll()
                    // /api/auth/status + /health 放行为票19（TSP 登录页须未登录可探状态；
                    // setup 为首用户引导，重复调用后端业务校验拒绝）
                    // 全市场 dump 导入为管理面操作（票13），仅 ADMIN
                    .requestMatchers("/api/data/dump/**").hasRole("ADMIN")
                    // 复权双源同步为管理面操作（票14），仅 ADMIN；差异查询仅认证即可
                    .requestMatchers("/api/data/adjustment/sync").hasRole("ADMIN")
                    // 管道手动重跑为管理面操作（票15），仅 ADMIN；job 历史/质量指标仅认证
                    .requestMatchers("/api/data/pipeline/*/rerun").hasRole("ADMIN")
                    // 估值缓存全市场刷新为管理面操作（票 M2-08），仅 ADMIN；选股侧只读缓存
                    .requestMatchers("/api/data/valuations/refresh").hasRole("ADMIN")
                    // SYSTEM 凭证池只读查询为管理面操作（票18），仅 ADMIN
                    .requestMatchers("/api/admin/**").hasRole("ADMIN")
                    // 用户体系 v2（ADR-0006 增补）：公共只读市场面——匿名 GET 可看。
                    // 行情聚合/梯队/热力/概念行业/知识库/基金/事件/AI 日报均为全局
                    // 非用户级数据（guest 安全审计：各 controller 无 UserContextResolver
                    // 依赖，ReportTspController GET 门面已移除）；写操作与用户级面
                    // （自选/提醒/研究/跟踪/设置/管道/挖掘）仍一律认证。仅放 GET，
                    // POST/PUT/DELETE 落 anyRequest().authenticated()。
                    .requestMatchers(HttpMethod.GET,
                            "/api/overview/**",
                            "/api/intraday/indices",
                            "/api/index/daily",
                            "/api/stock/detail",
                            "/api/screener/limit-ladder",
                            "/api/heatmap/sectors",
                            "/api/ext-data/**",
                            "/api/knowledge/entries", "/api/knowledge/entries/*",
                            // M33：holdings 与三面同为基金公开披露资料（fuyao，
                            // user-system「公共市场面」行），接入时白名单漏配
                            "/api/fund/profile", "/api/fund/nav", "/api/fund/snapshot",
                            "/api/fund/holdings",
                            "/api/events/calendar", "/api/events/earnings", "/api/events/*",
                            "/api/ai/reports", "/api/ai/reports/*",
                            "/api/market-recap/reports", "/api/stock-analysis/reports",
                            "/api/financials/reports", "/api/financials/status",
                            "/api/regime/coverage",
                            // M82：股指期货简报（wangwang 吸收件，非用户数据）
                            "/api/futures/*",
                            "/api/data/status").permitAll()
                    .anyRequest().authenticated())
            .exceptionHandling(handling -> handling
                    .authenticationEntryPoint((request, response, ex) ->
                            response.sendError(401)))
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED));
        return http.build();
    }
}
