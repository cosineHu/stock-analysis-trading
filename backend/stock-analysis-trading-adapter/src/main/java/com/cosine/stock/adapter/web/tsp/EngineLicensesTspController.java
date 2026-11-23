package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.client.exception.SettingsPanelErrors;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 引擎扩展包与授权（vendor v0.4.1 新增面，M100 占位）。
 *
 * <p><b>为什么是占位</b>：这一族是上游 tivelo 引擎的**授权与扩展包分发**面——
 * 引擎身份（identity）签发、lease 租用、扩展包 stage/switch/uninstall。它服务于
 * 引擎进程本身（上游是商业授权模型），本仓无引擎则无授权对象。
 *
 * <p>本批做**如实拒绝**（PANEL-001 语义 400），vendor 设置页的「导入中心」打开
 * 时看到诚实的「本部署未接入」，而非 404。
 *
 * <p>注意：这与既有的 {@code /api/extension-packages}（页面插件包，本仓已真做
 * 如实拒绝）是**不同族**——上游 v0.4.1 把引擎扩展包独立成了 engine-* 前缀。
 */
@RestController
@RequestMapping("/api")
public class EngineLicensesTspController {

    private static final String MSG =
            "引擎授权与扩展包本部署未接入（需独立引擎进程；页面插件包见 /api/extension-packages）";

    /** GET /api/engine-licenses：身份与租约。 */
    @GetMapping("/engine-licenses")
    public Map<String, Object> licenses() {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-licenses/identity：签发引擎身份。 */
    @PostMapping("/engine-licenses/identity")
    public Map<String, Object> createIdentity(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** GET /api/engine-extension-packages：候选扩展包清单。 */
    @GetMapping("/engine-extension-packages")
    public Map<String, Object> packages() {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-extension-packages/stage：暂存扩展包。 */
    @PostMapping("/engine-extension-packages/stage")
    public Map<String, Object> stage(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-extension-packages/{digest}/license：绑定授权。 */
    @PostMapping("/engine-extension-packages/{digest}/license")
    public Map<String, Object> bindLicense(@PathVariable String digest,
                                           @RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-extension-packages/{digest}/switch：切换活动版本。 */
    @PostMapping("/engine-extension-packages/{digest}/switch")
    public Map<String, Object> switchPackage(@PathVariable String digest,
                                             @RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }

    /** POST /api/engine-extension-packages/pro-dynamic/uninstall：卸载动态包。 */
    @PostMapping("/engine-extension-packages/pro-dynamic/uninstall")
    public Map<String, Object> uninstall(@RequestBody(required = false) Map<String, Object> body) {
        throw SettingsPanelErrors.panelDisabled(MSG);
    }
}
