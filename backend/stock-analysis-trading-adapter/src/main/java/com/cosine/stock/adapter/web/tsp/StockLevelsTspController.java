package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.analysis.StockLevelsQryExe;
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
        return levelsQry.levels(symbol, days);
    }
}
