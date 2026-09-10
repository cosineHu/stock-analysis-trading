package com.cosine.stock.adapter.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 移动端 SPA 根入口（票 M9-07）：/m → forward /m/index.html（dist 托管见
 * {@link MobileHostingConfig}）。SPA 站内路由 /m/daily 等由前端 history 接管；
 * 生产深链刷新（/m/daily 直接 F5）404 为 MVP 已知限制（deviations M9）。
 */
@RestController
public class MobileRootController {

    @GetMapping("/m")
    public String mobileRoot() {
        return "forward:/m/index.html";
    }
}
