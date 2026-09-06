package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.infrastructure.storage.pipeline.DataQualitySnapshotStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

/**
 * 数据质量指标查询端点（票15）：GET /api/data/quality/latest ——最近一次
 * 盘后质量校验快照（日K缺失率/双源差异率/异常值计数 + 明细）。认证用户可读。
 */
@RestController
@RequestMapping("/api/data/quality")
public class QualityController {

    private final DataQualitySnapshotStore snapshotStore;

    public QualityController(DataQualitySnapshotStore snapshotStore) {
        this.snapshotStore = snapshotStore;
    }

    @GetMapping("/latest")
    public SingleResponse<Optional<DataQualitySnapshotStore.QualitySnapshot>> latest() {
        return SingleResponse.of(snapshotStore.findLatest());
    }
}
