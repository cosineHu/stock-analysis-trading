package com.cosine.stock.adapter.web.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * Web 安全过滤链（ADR-0006：统一登录体系；TSP 兼容端点同样走本链，
 * 仅放行注册与登录）。会话由 Redis 承载（spring-session-data-redis）。
 * 未认证统一 401（api-contract：前端 401 → 全局登录跳转）。
 */
@Configuration
@EnableWebSecurity
public class WebSecurityConfig {

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http.csrf(csrf -> csrf.disable())          // 纯 JSON API + 会话认证
            .authorizeHttpRequests(auth -> auth
                    .requestMatchers("/api/auth/register", "/api/auth/login", "/api/auth/setup",
                            "/api/auth/status", "/health").permitAll()
                    // 移动端 PWA 静态壳（票 08 顺路修复）：壳/SW/图标无敏感数据，
                    // 登录页本身就需要壳；数据面仍全部经 /api/** 认证
                    .requestMatchers("/m/**").permitAll()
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
                    .anyRequest().authenticated())
            .exceptionHandling(handling -> handling
                    .authenticationEntryPoint((request, response, ex) ->
                            response.sendError(401)))
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED));
        return http.build();
    }
}
