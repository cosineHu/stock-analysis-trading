package com.cosine.stock.app.user.executor;

import com.cosine.stock.infrastructure.storage.user.UserEntity;
import com.cosine.stock.infrastructure.storage.user.UserRepository;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;

/**
 * 当前登录用户上下文（username → userId）。设置中心等用户级端点共用。
 */
@Component
public class UserContextResolver {

    private final UserRepository userRepository;

    public UserContextResolver(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new IllegalStateException("no authenticated user in context");
        }
        String username = authentication.getName();
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalStateException("authenticated user missing in store: " + username))
                .getId();
    }

    /**
     * 匿名/未认证 → null（不抛）：用户体系 v2 公共只读面（ADR-0006 增补）上，
     * 密钥链/偏好链需要对「游客」显式降级而非异常。anonymous token 的
     * isAuthenticated() 恒 true，须按类型显式排除。
     */
    public Long currentUserIdOrNull() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        return userRepository.findByUsername(authentication.getName())
                .map(UserEntity::getId)
                .orElse(null);
    }

    /** 当前登录 username（SSE 定向推送等按 username 键控的通道使用）。 */
    public String currentUsername() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new IllegalStateException("no authenticated user in context");
        }
        return authentication.getName();
    }
}
