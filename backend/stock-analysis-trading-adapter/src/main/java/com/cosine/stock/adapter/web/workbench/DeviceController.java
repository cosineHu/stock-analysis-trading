package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.notify.executor.DeviceExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.dto.DeviceRegisterCmd;
import com.cosine.stock.client.dto.DeviceTokenVO;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * App 设备推送注册（M10a 票02，§11.5-2）：POST /api/devices/register（Bearer 认证，
 * upsert by user+platform+channel）。分发 Gateway（极光聚合）M10b 实接，本期落库面。
 */
@RestController
@RequestMapping("/api/devices")
public class DeviceController {

    private final DeviceExe deviceExe;
    private final UserContextResolver userContextResolver;

    public DeviceController(DeviceExe deviceExe, UserContextResolver userContextResolver) {
        this.deviceExe = deviceExe;
        this.userContextResolver = userContextResolver;
    }

    @PostMapping("/register")
    public SingleResponse<DeviceTokenVO> register(@RequestBody DeviceRegisterCmd cmd) {
        return SingleResponse.of(deviceExe.register(userContextResolver.currentUserId(), cmd));
    }
}
