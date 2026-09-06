package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.adjustment.executor.AdjustmentDiscrepancyStore;
import com.cosine.stock.app.adjustment.executor.AdjustmentSyncExe;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 复权双源同步端点（票14）。
 * POST /api/data/adjustment/sync  触发一次双源合并（ADMIN，角色限制在 WebSecurityConfig）；
 * GET  /api/data/adjustment/discrepancies  近期差异（超阈值告警 + 阈值内静默记录，
 * 均可查来源）——认证用户可读。
 */
@RestController
@RequestMapping("/api/data/adjustment")
public class AdjustmentController {

    private final AdjustmentSyncExe adjustmentSyncExe;
    private final AdjustmentDiscrepancyStore discrepancyStore;

    public AdjustmentController(AdjustmentSyncExe adjustmentSyncExe,
                                AdjustmentDiscrepancyStore discrepancyStore) {
        this.adjustmentSyncExe = adjustmentSyncExe;
        this.discrepancyStore = discrepancyStore;
    }

    public record SyncCmd(List<String> symbols) {
    }

    @PostMapping("/sync")
    public SingleResponse<AdjustmentSyncExe.SyncResult> sync(@RequestBody SyncCmd cmd) {
        return SingleResponse.of(adjustmentSyncExe.sync(cmd.symbols()));
    }

    @GetMapping("/discrepancies")
    public SingleResponse<Map<String, Object>> discrepancies() {
        List<AdjustmentDiscrepancyStore.Entry> recent = discrepancyStore.recent();
        return SingleResponse.of(Map.of(
                "exceeded", recent.stream().filter(e -> e.discrepancy().exceeds()).toList(),
                "within", recent.stream().filter(e -> !e.discrepancy().exceeds()).toList()));
    }
}
