package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.MultiResponse;
import com.cosine.stock.client.dto.PoolEntryVO;
import com.cosine.stock.infrastructure.storage.datasource.SysDataSourcePoolStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * SYSTEM 凭证池管理员只读查询（票18 AC5）：GET /api/admin/data-source/pool。
 * 只回元数据（provider/label/keyVersion/donatedBy/enabled/hasKey）—— 密文列
 * （ciphertext/iv/auth_tag）绝不回传；解密仅发生在全局管道取 key 的瞬间，
 * 管理员界面无解密通道。角色限制在 WebSecurityConfig（hasRole ADMIN）。
 */
@RestController
@RequestMapping("/api/admin/data-source")
public class AdminDataSourceController {

    private final SysDataSourcePoolStore poolStore;

    public AdminDataSourceController(SysDataSourcePoolStore poolStore) {
        this.poolStore = poolStore;
    }

    @GetMapping("/pool")
    public MultiResponse<PoolEntryVO> pool() {
        List<PoolEntryVO> entries = poolStore.listMeta().stream()
                .map(m -> new PoolEntryVO(m.id(), m.provider(), m.label(), m.keyVersion(),
                        m.donatedBy(), m.enabled(), m.hasKey(), m.createdAt()))
                .toList();
        return MultiResponse.of(entries);
    }
}
