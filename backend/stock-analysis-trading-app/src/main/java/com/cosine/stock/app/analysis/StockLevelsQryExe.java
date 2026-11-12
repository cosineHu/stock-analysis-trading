package com.cosine.stock.app.analysis;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.PriceLevels;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 个股关键价位查询（上游 api/stock_analysis.py {@code GET /levels} 对偶）：
 * 11 类价位（压力支撑/枢轴点/前高前低/布林带/Keltner 短中长/ATR 通道/缺口/
 * 斐波那契/整数关口）+ 带状序列 + 摘要，纯内存计算（{@link PriceLevels}）。
 *
 * <p>样本面：本地 enriched 日K（前复权价 + turnover_rate，即上游 chip 模型
 * 与全部指标所需全集），按交易日分区取最近 {@code days} 个分区。上游取
 * {@code days*2} 个日历日（≈1.4×days 交易日）——本仓分区即交易日，按 days
 * 取整样本更贴「计算样本天数」字面义，偏离记录于
 * docs/scattered-endpoint-closeout-2026-11-12.md。
 *
 * <p>资产分流：本仓仅股票有日K enriched 分区（{@code kline_daily_enriched}）；
 * ETF/指数的独立 enriched 表无 turnover_rate 列（chip 模型必需的换手率缺
 * 数据源）——按上游空数据同款诚实空形返回（HTTP 200 + 全空 levels +
 * close=null + summary="无数据"），不造数。
 */
@Component
public class StockLevelsQryExe {

    static final int DAYS_MIN = 30;
    static final int DAYS_MAX = 500;
    static final int DAYS_DEFAULT = 120;

    private final ParquetEnrichedRepository enriched;
    private final ParquetInstrumentsRepository instruments;

    public StockLevelsQryExe(ParquetEnrichedRepository enriched,
                             ParquetInstrumentsRepository instruments) {
        this.enriched = enriched;
        this.instruments = instruments;
    }

    /** GET /api/stock-analysis/levels?symbol=&days= → 契约 map。 */
    public Map<String, Object> levels(String rawSymbol, Integer daysParam) {
        if (rawSymbol == null || rawSymbol.isBlank()) {
            throw new BizException("LEVELS-001", "symbol 不能为空");
        }
        int days = daysParam == null ? DAYS_DEFAULT : daysParam;
        if (days < DAYS_MIN || days > DAYS_MAX) {
            throw new BizException("LEVELS-002", "days 须在 30～500 之间");
        }
        String symbol = Thscode.normalize(rawSymbol.strip());
        String assetType = instruments.bySymbol(symbol)
                .map(ParquetInstrumentsRepository.InstrumentRow::type)
                .orElse(null);
        // 仅股票 enriched 分区含 chip 模型必需的 turnover_rate；其余类型诚实空形
        boolean stockLike = assetType == null || "stock".equals(assetType);
        List<EnrichedRow> rows = stockLike ? enriched.readDaily(symbol, days) : List.of();
        if (rows.isEmpty()) {
            return emptyShape(rawSymbol.strip());
        }
        PriceLevels.Result result = PriceLevels.compute(rows);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("levels", result.levels());
        out.put("close", result.close());
        out.put("summary", result.summary());
        out.put("symbol", rawSymbol.strip());
        out.put("dates", rows.stream().map(r -> r.date().toString()).toList());
        out.put("series", result.series());
        return out;
    }

    /** 上游空数据分支同款：全空 levels + close null + "无数据"（HTTP 200，非错误）。 */
    private static Map<String, Object> emptyShape(String symbol) {
        Map<String, Object> levels = new LinkedHashMap<>();
        for (String key : List.of("sr", "pivot", "extreme", "boll", "keltner_s",
                "keltner_m", "keltner_l", "atr_stop", "gap", "fib", "round")) {
            levels.put(key, List.of());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("levels", levels);
        out.put("close", null);
        out.put("summary", "无数据");
        out.put("symbol", symbol);
        out.put("dates", List.of());
        out.put("series", Map.of());
        return out;
    }
}
