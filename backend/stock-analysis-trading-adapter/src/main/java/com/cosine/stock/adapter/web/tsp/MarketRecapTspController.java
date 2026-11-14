package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.review.executor.AuctionBenchmarkQryExe;
import com.cosine.stock.app.review.executor.DragonTigerQryExe;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 复盘页数据面（上游 api/market_recap.py 两端点对偶，fuyao 专有）。
 *
 * <p>GET /api/market-recap/dragon-tiger：龙虎榜三榜聚合（全部/机构/游资）。
 * GET /api/market-recap/auction-benchmark：盘前风向标（竞价名单 + 本地日K
 * 真实收益 enrich）。
 *
 * <p>两端的「无密钥/取数失败/非交易日回退」都用载荷内 {@code state} 字段表达
 * （ok / fallback_prev / source_unavailable / no_data），HTTP 恒 200——前端
 * DragonTigerPayload / AuctionBenchmarkPayload 按此降级渲染，不把数据可得性
 * 伪装成传输错误。date 参数格式错误除外（400，上游同语义）。
 */
@RestController
@RequestMapping("/api/market-recap")
public class MarketRecapTspController {

    private final DragonTigerQryExe dragonTiger;
    private final AuctionBenchmarkQryExe auctionBenchmark;

    public MarketRecapTspController(DragonTigerQryExe dragonTiger,
                                    AuctionBenchmarkQryExe auctionBenchmark) {
        this.dragonTiger = dragonTiger;
        this.auctionBenchmark = auctionBenchmark;
    }

    /** GET /api/market-recap/dragon-tiger?date=YYYY-MM-DD（缺省=最近本地交易日）。 */
    @GetMapping("/dragon-tiger")
    public Map<String, Object> dragonTiger(
            @RequestParam(required = false) String date) {
        return dragonTiger.query(parseDate(date));
    }

    /** GET /api/market-recap/auction-benchmark?date=YYYY-MM-DD（缺省=当日）。 */
    @GetMapping("/auction-benchmark")
    public Map<String, Object> auctionBenchmark(
            @RequestParam(required = false) String date) {
        return auctionBenchmark.query(parseDate(date));
    }

    private static LocalDate parseDate(String date) {
        if (date == null || date.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(date);
        } catch (DateTimeParseException e) {
            throw new BizException("RECAP-002",
                    "date 格式应为 YYYY-MM-DD, 收到: " + date);
        }
    }
}
