package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.notify.executor.NotifyRouteCmdExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.dto.NotifyRouteCmd;
import com.cosine.stock.client.dto.NotifyRouteVO;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 设置中心之事件路由（票17）：/api/settings/notify/routes —— 每用户每事件类型一条
 * （UNIQUE(user_id, event_type)，PUT 即 upsert），单事件可绑定多渠道（AC4）。
 */
@RestController
@RequestMapping("/api/settings/notify/routes")
public class NotifyRouteController {

    private final NotifyRouteCmdExe notifyRouteCmdExe;
    private final UserContextResolver userContextResolver;

    public NotifyRouteController(NotifyRouteCmdExe notifyRouteCmdExe,
                                 UserContextResolver userContextResolver) {
        this.notifyRouteCmdExe = notifyRouteCmdExe;
        this.userContextResolver = userContextResolver;
    }

    /** 设置（upsert）某事件类型的路由：渠道集合 + throttle_sec + 免打扰时段。 */
    @PutMapping
    public SingleResponse<NotifyRouteVO> put(@RequestBody NotifyRouteCmd cmd) {
        return SingleResponse.of(notifyRouteCmdExe.put(userContextResolver.currentUserId(), cmd));
    }

    @GetMapping("/list")
    public SingleResponse<List<NotifyRouteVO>> list() {
        return SingleResponse.of(notifyRouteCmdExe.list(userContextResolver.currentUserId()));
    }

    /**
     * 删除本人某事件类型的路由（M111）：`DELETE /api/settings/notify/routes/{eventType}`。
     *
     * <p>此前只有 PUT 与 GET-list——保存路由后**没有撤销入口**（清空渠道集合会被
     * NOTIFY-006 拒），配置面只能加不能减。未知 eventType → NOTIFY-005（400，与 PUT
     * 同一白名单）；本人名下无该行 → NOTIFY-007（404）。跨用户删不掉：store 的
     * DELETE 按 user_id 限定。
     */
    @DeleteMapping("/{eventType}")
    public SingleResponse<Void> delete(@PathVariable String eventType) {
        notifyRouteCmdExe.delete(userContextResolver.currentUserId(), eventType);
        return SingleResponse.of(null);
    }
}
