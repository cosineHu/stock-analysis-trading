package com.cosine.stock.adapter.web.workbench;

import com.cosine.stock.client.dto.MinVersionVO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * App 版本协商（M10a 票02，§11.5-3）：GET /api/app/min-version（免认证——App 启动期
 * 无凭据即可协商；X-Api-Version 服务端记录不强制，M10a 不做拦截）。缺省 "0.0.0"
 * （app.app-version.min/latest 未配置即不强制任何版本）。
 */
@RestController
@RequestMapping("/api/app")
public class AppVersionController {

    private final String minVersion;
    private final String latestVersion;

    public AppVersionController(@Value("${app.app-version.min:0.0.0}") String minVersion,
                                @Value("${app.app-version.latest:0.0.0}") String latestVersion) {
        this.minVersion = minVersion;
        this.latestVersion = latestVersion;
    }

    @GetMapping("/min-version")
    public MinVersionVO minVersion() {
        return new MinVersionVO(minVersion, latestVersion);
    }
}
