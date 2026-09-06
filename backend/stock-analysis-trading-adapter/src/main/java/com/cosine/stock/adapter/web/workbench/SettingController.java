package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.app.setting.executor.UserSecretCmdExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 设置中心骨架（票09）：配置链解析 + 用户覆盖 + 密钥三件套端点。
 */
@RestController
@RequestMapping("/api/settings")
public class SettingController {

    private final SettingResolveQryExe settingResolveQryExe;
    private final UserSecretCmdExe userSecretCmdExe;
    private final UserContextResolver userContextResolver;

    public SettingController(SettingResolveQryExe settingResolveQryExe,
                             UserSecretCmdExe userSecretCmdExe,
                             UserContextResolver userContextResolver) {
        this.settingResolveQryExe = settingResolveQryExe;
        this.userSecretCmdExe = userSecretCmdExe;
        this.userContextResolver = userContextResolver;
    }

    @GetMapping("/resolved/{configKey}")
    public SingleResponse<SettingResolveQryExe.Resolved> resolved(@PathVariable String configKey) {
        return SingleResponse.of(settingResolveQryExe.resolve(userContextResolver.currentUserId(), configKey));
    }

    @PutMapping("/user/{configKey}")
    public SingleResponse<Void> setUserValue(@PathVariable String configKey,
                                             @RequestBody Map<String, String> body) {
        settingResolveQryExe.setUserValue(userContextResolver.currentUserId(), configKey, body.get("value"));
        return SingleResponse.of(null);
    }

    @DeleteMapping("/user/{configKey}")
    public SingleResponse<Void> deleteUserValue(@PathVariable String configKey) {
        settingResolveQryExe.deleteUserValue(userContextResolver.currentUserId(), configKey);
        return SingleResponse.of(null);
    }

    @PutMapping("/secrets/{provider}")
    public SingleResponse<Map<String, String>> storeSecret(@PathVariable String provider,
                                                           @RequestBody Map<String, String> body) {
        String mask = userSecretCmdExe.store(userContextResolver.currentUserId(), provider, body.get("value"));
        return SingleResponse.of(Map.of("masked", mask));
    }

    @GetMapping("/secrets/{provider}")
    public SingleResponse<Map<String, String>> maskedSecret(@PathVariable String provider) {
        return SingleResponse.of(userSecretCmdExe
                .masked(userContextResolver.currentUserId(), provider)
                .map(mask -> Map.of("masked", mask))
                .orElseGet(() -> Map.of("masked", "")));
    }
}
