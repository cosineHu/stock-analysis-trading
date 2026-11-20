package com.cosine.stock.adapter.web;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * 移动端 SPA 根入口（票 M9-07；票 08 修正 forward 语义）：/m → 服务器端转发到
 * /m/index.html（dist 托管见 {@link MobileHostingConfig}）。@RestController 的
 * String 返回值是响应体——"forward:" 前缀字符串会原样输出（票 08 生产入口
 * 实测暴露），须走 RequestDispatcher 真转发。SPA 站内路由 /m/daily 等由前端
 * history 接管；生产深链刷新（/m/daily 直接 F5）404 为 MVP 已知限制（deviations M9）。
 */
@RestController
public class MobileRootController {

    /** M34：/m/（尾斜杠）一并映射——PathPattern 尾斜杠敏感，/m/** 不匹配 /m/。 */
    @GetMapping({"/m", "/m/"})
    public void mobileRoot(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        request.getRequestDispatcher("/m/index.html").forward(request, response);
    }
}
