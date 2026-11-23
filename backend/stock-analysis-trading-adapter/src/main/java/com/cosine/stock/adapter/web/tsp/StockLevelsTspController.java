package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.analysis.StockLevelsQryExe;
import com.cosine.stock.domain.market.Thscode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 个股关键价位（上游 api/stock_analysis.py {@code GET /levels} 对偶，图表
 * markLine 数据源）。计算与分流语义见 {@link StockLevelsQryExe}；days 越界
 * 走 BizException 缺省 400（LEVELS-002），空数据是 HTTP 200 诚实空形。
 */
@RestController
public class StockLevelsTspController {

    private final StockLevelsQryExe levelsQry;

    public StockLevelsTspController(StockLevelsQryExe levelsQry) {
        this.levelsQry = levelsQry;
    }

    /** GET /api/stock-analysis/levels?symbol=&days= → {levels, close, summary, symbol, dates, series}。 */
    @GetMapping("/api/stock-analysis/levels")
    public Map<String, Object> levels(@RequestParam String symbol,
                                      @RequestParam(required = false) Integer days) {
        // M94：symbol 形状非法 → 400（此前 IAE 未捕获 → 500）。
        // 空串**不在此拦**：那是「没填」而非「填错」，由 StockLevelsQryExe 抛
        // LEVELS-001（更具体的语义码）。若在此一并拦成 PARAM-INVALID，
        // LEVELS-001 就成了永远走不到的死代码。
        if (!symbol.isBlank() && !Thscode.isValid(symbol)) {
            throw new BizException("PARAM-INVALID",
                    "symbol 非法（须 6 位数字或 000000.SH/.SZ/.BJ）: " + symbol);
        }
        return levelsQry.levels(symbol, days);
    }
}
