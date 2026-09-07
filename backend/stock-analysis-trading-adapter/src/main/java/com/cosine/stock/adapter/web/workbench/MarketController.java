package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.market.executor.MarketIndicatorsQryExe;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 市场级派生指标查询端点（票 M2-05；§10.1 四件，workbench/COLA Response 风格，
 * ADR-0006——新端点族不在 api-contract TSP 契约内）。
 * 市场指标为<b>全局数据</b>（ADR-0004：市场数据不随用户隔离），认证用户皆可读
 * （默认鉴权链 anyRequest().authenticated()）；温度计的「权重」才是用户级配置
 * （config_definitions market.temperature.weights，经 /api/settings 族端点调整）。
 */
@RestController
@RequestMapping("/api/market/indicators")
public class MarketController {

    private final MarketIndicatorsQryExe marketIndicatorsQryExe;

    public MarketController(MarketIndicatorsQryExe marketIndicatorsQryExe) {
        this.marketIndicatorsQryExe = marketIndicatorsQryExe;
    }

    /**
     * GET /api/market/indicators/latest ——最新日快照；可选 date（as-of 语义：
     * ≤ 该日的最近快照，date 为分区日即精确取该日）。无任何落盘 → data null。
     */
    @GetMapping("/latest")
    public SingleResponse<Optional<ParquetMarketIndicatorsRepository.DatedIndicators>> latest(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return SingleResponse.of(date == null
                ? marketIndicatorsQryExe.latest()
                : marketIndicatorsQryExe.latestAsOf(date));
    }

    /** GET /api/market/indicators?from=&amp;to= ——[from,to] 闭区间日快照（升序）。 */
    @GetMapping
    public SingleResponse<List<ParquetMarketIndicatorsRepository.DatedIndicators>> range(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return SingleResponse.of(marketIndicatorsQryExe.range(from, to));
    }
}
