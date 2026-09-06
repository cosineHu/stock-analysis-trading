package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.data.executor.DataSourceCredentialCmdExe;
import com.cosine.stock.app.data.executor.UserRoutingCmdExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.dto.DataSourceCmd;
import com.cosine.stock.client.dto.DataSourceVO;
import com.cosine.stock.client.dto.EffectiveRouteVO;
import com.cosine.stock.client.dto.UserRoutingCmd;
import com.cosine.stock.client.dto.UserRoutingVO;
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
 * 设置中心之数据源凭证（票18）：/api/settings/datasources CRUD + probe + 捐赠，
 * /api/settings/datasources/routing 用户级数据集路由偏好。
 * api key 只收明文（写入 user_secrets datasource:{id}）、只回掩码（AC1）；
 * probe 按档位探测能力并回写 capabilities（AC2）；路由偏好仅影响按需取数（AC3）。
 */
@RestController
@RequestMapping("/api/settings/datasources")
public class DataSourceController {

    private final DataSourceCredentialCmdExe dataSourceCredentialCmdExe;
    private final UserRoutingCmdExe userRoutingCmdExe;
    private final UserContextResolver userContextResolver;

    public DataSourceController(DataSourceCredentialCmdExe dataSourceCredentialCmdExe,
                                UserRoutingCmdExe userRoutingCmdExe,
                                UserContextResolver userContextResolver) {
        this.dataSourceCredentialCmdExe = dataSourceCredentialCmdExe;
        this.userRoutingCmdExe = userRoutingCmdExe;
        this.userContextResolver = userContextResolver;
    }

    @PostMapping
    public SingleResponse<DataSourceVO> create(@RequestBody DataSourceCmd cmd) {
        return SingleResponse.of(
                dataSourceCredentialCmdExe.create(userContextResolver.currentUserId(), cmd));
    }

    @GetMapping("/list")
    public SingleResponse<List<DataSourceVO>> list() {
        return SingleResponse.of(
                dataSourceCredentialCmdExe.list(userContextResolver.currentUserId()));
    }

    @PutMapping("/{id}")
    public SingleResponse<DataSourceVO> update(@PathVariable long id, @RequestBody DataSourceCmd cmd) {
        return SingleResponse.of(
                dataSourceCredentialCmdExe.update(userContextResolver.currentUserId(), id, cmd));
    }

    @DeleteMapping("/{id}")
    public SingleResponse<Void> delete(@PathVariable long id) {
        dataSourceCredentialCmdExe.delete(userContextResolver.currentUserId(), id);
        return SingleResponse.of(null);
    }

    /** 按档位探测能力并回写 capabilities；失败以 valid=false 表达，不抛 500（AC2）。 */
    @PostMapping("/{id}/probe")
    public SingleResponse<DataSourceCredentialCmdExe.ProbeResult> probe(@PathVariable long id) {
        return SingleResponse.of(
                dataSourceCredentialCmdExe.probe(userContextResolver.currentUserId(), id));
    }

    /** opt-in 捐赠凭证入全局池（登记贡献标记，池内加密，AC6）；返回池条目 id。 */
    @PostMapping("/{id}/donate")
    public SingleResponse<Long> donate(@PathVariable long id) {
        return SingleResponse.of(
                dataSourceCredentialCmdExe.donate(userContextResolver.currentUserId(), id));
    }

    // ---------------- 用户数据集路由偏好（AC3） ----------------

    @PutMapping("/routing")
    public SingleResponse<UserRoutingVO> setRouting(@RequestBody UserRoutingCmd cmd) {
        return SingleResponse.of(userRoutingCmdExe.set(userContextResolver.currentUserId(), cmd));
    }

    @GetMapping("/routing/list")
    public SingleResponse<List<UserRoutingVO>> routingList() {
        return SingleResponse.of(userRoutingCmdExe.list(userContextResolver.currentUserId()));
    }

    @DeleteMapping("/routing/{dataset}")
    public SingleResponse<Void> removeRouting(@PathVariable String dataset) {
        userRoutingCmdExe.remove(userContextResolver.currentUserId(), dataset);
        return SingleResponse.of(null);
    }

    /** 生效路由（用户偏好叠加票11 全局矩阵；source=USER/GLOBAL）。 */
    @GetMapping("/routing/effective")
    public SingleResponse<List<EffectiveRouteVO>> effectiveRouting() {
        return SingleResponse.of(userRoutingCmdExe.effective(userContextResolver.currentUserId()));
    }
}
