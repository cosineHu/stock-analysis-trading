package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.dump.executor.MarketDumpImporter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 全市场 dump 冷启动导入端点（票13，ADMIN 专用，COLA SingleResponse）。
 * POST /api/data/dump/import  触发一次导入（异步），返回进度快照；
 * GET  /api/data/dump/progress  进度 + 失败明细（可观测/续传判定）。
 * 角色限制在 WebSecurityConfig（hasRole ADMIN）。
 */
@RestController
@RequestMapping("/api/data/dump")
public class DumpImportController {

    private final MarketDumpImporter marketDumpImporter;

    public DumpImportController(MarketDumpImporter marketDumpImporter) {
        this.marketDumpImporter = marketDumpImporter;
    }

    @PostMapping("/import")
    public SingleResponse<Map<String, Object>> trigger() {
        return SingleResponse.of(marketDumpImporter.trigger());
    }

    @GetMapping("/progress")
    public SingleResponse<Map<String, Object>> progress() {
        return SingleResponse.of(marketDumpImporter.progress());
    }
}
