package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.market.executor.FuturesViewExe;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 股指期货简报面（M82——wangwang-etf IF 板块吸收件）：
 * GET /api/futures/if-brief → IF 主力快照 + 沪深300 基差 + 活跃度窗口。
 * 公共市场面（匿名游客可读，白名单三处同步——AGENTS.md 纪律）。
 */
@RestController
public class FuturesTspController {

    private final FuturesViewExe futures;

    public FuturesTspController(FuturesViewExe futures) {
        this.futures = futures;
    }

    /** GET /api/futures/if-brief：IF 主力基差 + 活跃度（fail-closed + last-good）。 */
    @GetMapping("/api/futures/if-brief")
    public Map<String, Object> ifBrief() {
        return futures.ifBrief();
    }
}
