package com.cosine.stock.adapter.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.web.error.ErrorAttributeOptions;
import org.springframework.boot.webmvc.error.DefaultErrorAttributes;
import org.springframework.boot.webmvc.error.ErrorAttributes;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.WebRequest;

/**
 * M92 错误响应脱敏：Spring 内建 {@code /error} 兜底体**绝不回吐堆栈**。
 *
 * <p><b>为什么不用 {@code server.error.include-stacktrace: never}</b>：本仓
 * {@code start/pom.xml} 带 {@code spring-boot-devtools}（runtime/optional）。
 * devtools 的 {@code DevToolsPropertyDefaultsPostProcessor} 在环境准备阶段把
 * {@code server.error.include-stacktrace} 覆写成 {@code always}，优先级高于
 * {@code application.yaml}——实测：yaml 里写 never 后重启，
 * {@code GET /api/kline/daily?symbol=x} 仍回吐完整堆栈（含内部类全名/包结构/
 * 调用链）。fat jar 侧 {@code excludeDevtools=true} 不带 devtools 所以本来安全，
 * 但「本地/dev 泄漏、生产不泄漏」这种差异本身就是隐患，且谁改了打包方式就漏。
 *
 * <p>因此改在**代码层**钉死：替换 {@link ErrorAttributes} bean，把选项里所有
 * 可能携带内部细节的字段强制关掉（{@link ErrorAttributeOptions} 是请求期求值，
 * devtools 的静态属性默认值管不到这里）。业务错误仍走
 * {@link GlobalExceptionHandler}（{@code BizException} → 结构化 errCode/errMessage），
 * 那是**有意设计的对外契约**，不经过本类。
 *
 * <p>保留字段：{@code timestamp/status/error/path}——前端据 status 分流、日志据
 * path 定位，都是无内部细节的公共信息。去掉：{@code trace}（堆栈）、
 * {@code message}（可能含 SQL/路径）、{@code exception}（类名）、
 * {@code errors}（绑定明细）。
 */
@Configuration
public class ErrorDisclosureConfig {

    /**
     * {@code @Primary} 是必需的：Spring Boot 的 {@code ErrorMvcAutoConfiguration}
     * 也注册一个 {@code errorAttributes} bean（{@code @ConditionalOnMissingBean}
     * 在用户配置之前评估），实测不加本注解时注入到的仍是默认实现（message 仍外发）。
     * 加 {@code @Primary} 让所有按类型注入点都拿到这个脱敏实现。
     */
    @Bean
    @org.springframework.context.annotation.Primary
    public ErrorAttributes errorAttributes() {
        return new DefaultErrorAttributes() {
            @Override
            public Map<String, Object> getErrorAttributes(WebRequest webRequest,
                                                          ErrorAttributeOptions options) {
                Map<String, Object> raw = super.getErrorAttributes(webRequest, options);
                Map<String, Object> safe = new LinkedHashMap<>();
                // 白名单而非黑名单：新增字段默认不外发（Spring 升级加了新键也不会漏）
                for (String key : new String[]{"timestamp", "status", "error", "path"}) {
                    if (raw.containsKey(key)) {
                        safe.put(key, raw.get(key));
                    }
                }
                return safe;
            }
        };
    }
}
