package com.cosine.stock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

/**
 * 会话 cookie 组合根配置（spring-session 依赖只在 start 模块）。
 *
 * <p>M155 跨站写防护①（上游 255c2e5d4 同风险面对应）：SESSION cookie SameSite
 * 显式 Lax——与浏览器默认值一致，显式化防未来默认漂移；跨站请求不携会话 cookie
 * （认证自败），配合 adapter 层 {@code CrossSiteWriteGuardFilter} 的
 * Sec-Fetch-Site: cross-site 显式拒面（防护②）。
 */
@Configuration
public class SessionCookieConfig {

    @Bean
    public CookieSerializer cookieSerializer() {
        DefaultCookieSerializer serializer = new DefaultCookieSerializer();
        serializer.setSameSite("Lax");
        return serializer;
    }
}
