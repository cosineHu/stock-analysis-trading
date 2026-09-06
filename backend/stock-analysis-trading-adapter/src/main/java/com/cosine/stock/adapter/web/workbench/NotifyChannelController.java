package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.notify.executor.NotifyChannelCmdExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.dto.NotifyChannelCmd;
import com.cosine.stock.client.dto.NotifyChannelVO;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 设置中心之推送渠道（票17）：/api/settings/notify/channels CRUD + 测试消息。
 * config 内敏感字段写入 user_secrets（notify-channel:{id}）、响应只回 secret_ref + hasSecret
 * （无明文密钥，AC2）；测试消息失败以 ok=false 表达（AC3）。
 */
@RestController
@RequestMapping("/api/settings/notify/channels")
public class NotifyChannelController {

    private final NotifyChannelCmdExe notifyChannelCmdExe;
    private final UserContextResolver userContextResolver;

    public NotifyChannelController(NotifyChannelCmdExe notifyChannelCmdExe,
                                   UserContextResolver userContextResolver) {
        this.notifyChannelCmdExe = notifyChannelCmdExe;
        this.userContextResolver = userContextResolver;
    }

    @PostMapping
    public SingleResponse<NotifyChannelVO> create(@RequestBody NotifyChannelCmd cmd) {
        return SingleResponse.of(notifyChannelCmdExe.create(userContextResolver.currentUserId(), cmd));
    }

    @GetMapping("/list")
    public SingleResponse<List<NotifyChannelVO>> list() {
        return SingleResponse.of(notifyChannelCmdExe.list(userContextResolver.currentUserId()));
    }

    @PutMapping("/{id}")
    public SingleResponse<NotifyChannelVO> update(@PathVariable long id, @RequestBody NotifyChannelCmd cmd) {
        return SingleResponse.of(notifyChannelCmdExe.update(userContextResolver.currentUserId(), id, cmd));
    }

    @DeleteMapping("/{id}")
    public SingleResponse<Void> delete(@PathVariable long id) {
        notifyChannelCmdExe.delete(userContextResolver.currentUserId(), id);
        return SingleResponse.of(null);
    }

    /** 测试消息：解密 secret → 网关直投（绕路由/throttle/免打扰）；失败 ok=false 不抛 500。 */
    @PostMapping("/{id}/test")
    public SingleResponse<NotifyChannelCmdExe.TestResult> test(@PathVariable long id) {
        return SingleResponse.of(notifyChannelCmdExe.testSend(userContextResolver.currentUserId(), id));
    }
}
