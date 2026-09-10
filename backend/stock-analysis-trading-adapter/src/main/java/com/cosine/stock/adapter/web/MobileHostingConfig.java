package com.cosine.stock.adapter.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Paths;

/**
 * 移动端 PWA 产物静态托管（票 M9-07，§11.2 双前端同域部署）：/m/** →
 * frontend/mobile dist 构建产物（vite build，base=/m/）。
 *
 * <p>dev 工作流不经此处（vite dev server 自持 + proxy /api）；生产从 /m/ 进入
 * 后为 SPA 站内导航。深链刷新（/m/daily 直接刷新）在无 SPA fallback 时 404——
 * MVP 记录限制（deviations M9-G），fallback 控制器待部署形态确定后补。
 * 目录缺省 {@code ../frontend/mobile/dist}（dev cwd=backend/）；产物未构建时
 * /m/** 404（同 PWA 校验跳过语义，不抛）。
 */
@Configuration
public class MobileHostingConfig implements WebMvcConfigurer {

    private final String distDir;

    public MobileHostingConfig(@Value("${app.mobile.dist-dir:../frontend/mobile/dist}") String distDir) {
        this.distDir = distDir;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/m/**")
                .addResourceLocations("file:" + Paths.get(distDir).toAbsolutePath().normalize() + "/")
                .setCachePeriod(60);
    }
}
