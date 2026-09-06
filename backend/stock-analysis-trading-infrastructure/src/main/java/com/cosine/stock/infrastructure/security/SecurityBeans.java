package com.cosine.stock.infrastructure.security;

import com.cosine.stock.infrastructure.config.AuthProperties;
import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;

/**
 * 安全基础设施 bean（无 web 依赖）。
 * SecurityFilterChain（web 过滤链）在 adapter 层装配（ADR-0001：web 关注点归 adapter）。
 */
@Configuration
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityBeans {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();   // 领域/应用层可注入测试时钟
    }

    @Bean
    public UserDetailsService userDetailsService(UserRepository userRepository) {
        return username -> userRepository.findByUsername(username)
                .map(SecurityBeans::toUserDetails)
                .orElseThrow(() -> new UsernameNotFoundException("user not found"));
    }

    private static UserDetails toUserDetails(UserEntity user) {
        return User.withUsername(user.getUsername())
                .password(user.getPasswordHash())
                .roles(user.getRole())
                .disabled(!"ACTIVE".equals(user.getStatus()))
                .build();
    }
}
