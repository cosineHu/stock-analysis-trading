package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.market.executor.StockDetailQryExe;
import com.cosine.stock.domain.market.Thscode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 个股详情聚合端点（参考「行情小助手」/stock/detail 面，用户目标 2026-09-13；
 * 设计 .scratch/stock-detail-groups/design.md）：GET /api/stock/detail?symbol=——
 * 快照/技术指标/所属概念热度单请求聚合（数据面与口径见
 * {@link StockDetailQryExe} 类注释；无数据源区块诚实 available=false）。
 * 公共只读市场面（用户体系 v2 矩阵：WebSecurityConfig 公共 GET 集）。
 */
@RestController
@RequestMapping("/api/stock")
public class StockDetailTspController {

    private final StockDetailQryExe stockDetailQryExe;

    public StockDetailTspController(StockDetailQryExe stockDetailQryExe) {
        this.stockDetailQryExe = stockDetailQryExe;
    }

    @GetMapping("/detail")
    public Map<String, Object> detail(@RequestParam String symbol) {
        // M94：symbol 形状非法 → 400（此前 Thscode.normalize 抛 IAE 未捕获 → 500，
        // 客户端会当服务端故障重试/告警，实际是自己传错了）
        if (!Thscode.isValid(symbol)) {
            throw new BizException("PARAM-INVALID",
                    "symbol 非法（须 6 位数字或 000000.SH/.SZ/.BJ）: " + symbol);
        }
        return stockDetailQryExe.detail(symbol);
    }
}
