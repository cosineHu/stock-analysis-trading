package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.client.exception.SettingsPanelErrors;

import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 扩展运行时泛型路由（M154 上游 ExtCollector/Page Pack 扩展引擎族）——
 * <b>如实拒绝</b>（PANEL-001 语义 400）：vendor {@code extensionRequest} 把
 * {@code /api/extensions/<extensionId>/<path>} 打到后端扩展运行时，由
 * MarketAccess facade + 参数化 ExtCollector + Page Pack 运行时槽位动态注册
 * 子路由；该机制依赖独立扩展引擎面，本仓无执行面（M100 研究引擎同口径，
 * 补记二百三十四）。不落 404 噪音：明确告知该功能在此部署不存在，已装的
 * 扩展/页面不会反复试探。五动词显式映射（任意方法统一拒绝，且端点对表
 * 工具 api_surface 可见——方法级 @RequestMapping 泛型注解不进端点清单）。
 */
@RestController
@RequestMapping("/api/extensions")
public class ExtensionsTspController {

    /** 扩展路由拒绝（文案带扩展 id 回显，单点五动词共享）。 */
    private static Map<String, Object> reject(String extensionId) {
        throw SettingsPanelErrors.panelDisabled(
                "扩展运行时本部署未接入（需扩展引擎：ExtCollector + Page Pack 槽位），"
                        + "扩展路由不可用: " + SettingsPanelErrors.safe(extensionId));
    }

    @GetMapping({"/{extensionId}", "/{extensionId}/**"})
    public Map<String, Object> get(@PathVariable String extensionId) {
        return reject(extensionId);
    }

    @PostMapping({"/{extensionId}", "/{extensionId}/**"})
    public Map<String, Object> post(@PathVariable String extensionId) {
        return reject(extensionId);
    }

    @PutMapping({"/{extensionId}", "/{extensionId}/**"})
    public Map<String, Object> put(@PathVariable String extensionId) {
        return reject(extensionId);
    }

    @DeleteMapping({"/{extensionId}", "/{extensionId}/**"})
    public Map<String, Object> delete(@PathVariable String extensionId) {
        return reject(extensionId);
    }

    @PatchMapping({"/{extensionId}", "/{extensionId}/**"})
    public Map<String, Object> patch(@PathVariable String extensionId) {
        return reject(extensionId);
    }
}
