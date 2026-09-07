package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.valuation.ValuationRefreshExe;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 估值缓存管理端点（票 M2-08，workbench COLA Response 风格，ADMIN 角色限定）。
 * POST /api/data/valuations/refresh（无请求体）：全市场按需刷新（enriched 最新
 * 分区为 universe），trade_date 打戳 = 取数日（今天，与调用方 as_of 无关——
 * fuyao 快照为最新口径）。批量优先（100 只/批）+ 批间限速，全市场耗时分钟级；
 * 上游未就绪（3002）不报错，结果 not_ready=true；完全失败以 rows=0 呈现。
 */
@RestController
@RequestMapping("/api/data/valuations")
public class ValuationAdminController {

    private final ValuationRefreshExe refreshExe;

    public ValuationAdminController(ValuationRefreshExe refreshExe) {
        this.refreshExe = refreshExe;
    }

    @PostMapping("/refresh")
    public SingleResponse<Map<String, Object>> refresh() {
        ValuationRefreshExe.RefreshResult result = refreshExe.refreshUniverse();
        return SingleResponse.of(Map.of(
                "batches", result.batches(),
                "rows", result.rows(),
                "not_ready", result.notReady()));
    }
}
