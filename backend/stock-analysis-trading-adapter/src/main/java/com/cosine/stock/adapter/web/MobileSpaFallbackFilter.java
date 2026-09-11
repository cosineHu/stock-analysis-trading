package com.cosine.stock.adapter.web;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 移动端 SPA 深链回退（票 08；deviations M9-G 遗留清偿）：/m/** 下的 GET 文档
 * 导航若 dist 内无对应产物（如 /m/login、/m/settings 站内路由刷新），forward 到
 * /m/index.html 由前端路由接管。资源存在（壳/SW/图标/带 hash 资产）照常走静态
 * 处理器；非 GET / 非 text/html Accept（脚本、fetch）不回退，404 照旧。
 *
 * <p>背景：静态处理器 404 后 Boot /error 派发被 security anyRequest().authenticated()
 * 拦成 401——浏览器文档导航收到无 challenge 的 401 直接渲染错误页
 * （net::ERR_HTTP_RESPONSE_CODE_FAILURE），登录页/通知深链全部不可达。
 * 过滤器注册于 security 之后（普通 @Component 默认 order），/m/** 已 permitAll。
 */
@Component
@Order(Integer.MAX_VALUE)
public class MobileSpaFallbackFilter implements Filter {

    private final Path distDir;

    public MobileSpaFallbackFilter(
            @Value("${app.mobile.dist-dir:../frontend/mobile/dist}") String distDir) {
        this.distDir = Paths.get(distDir).toAbsolutePath().normalize();
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (request instanceof HttpServletRequest req && response instanceof HttpServletResponse resp
                && "GET".equalsIgnoreCase(req.getMethod())
                && req.getRequestURI().startsWith("/m/")
                && acceptsHtml(req)
                && !resourceExists(req.getRequestURI())) {
            resp.reset();
            req.getRequestDispatcher("/m/index.html").forward(request, response);
            return;
        }
        chain.doFilter(request, response);
    }

    /** 仅文档导航回退（脚本/fetch 的 404 保持原样，不掩盖真实路径错误）。 */
    private static boolean acceptsHtml(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return accept != null && accept.contains("text/html");
    }

    /** dist 内产物存在性判定（normalize 防 ../ 逃逸；存在 = 交回静态处理器）。 */
    private boolean resourceExists(String requestUri) {
        String relative = requestUri.substring("/m/".length());
        Path resolved = distDir.resolve(relative).normalize();
        if (!resolved.startsWith(distDir)) {
            return false;
        }
        return Files.isRegularFile(resolved);
    }
}
