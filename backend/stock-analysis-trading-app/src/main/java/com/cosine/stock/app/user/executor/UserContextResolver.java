package com.cosine.stock.app.user.executor;

import com.cosine.stock.infrastructure.storage.user.UserRepository;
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

    /** 当前登录 username（SSE 定向推送等按 username 键控的通道使用）。 */
    public String currentUsername() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new IllegalStateException("no authenticated user in context");
        }
        return authentication.getName();
    }
}
