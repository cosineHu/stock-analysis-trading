package com.cosine.stock.app.screener;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 市场总览读面（票 M2-07）：market-snapshot 聚合 + 连板梯队（limit-ladder）。
 * 均以 enriched 最新交易日（或请求 as_of）为基准、无初筛过滤（全标的口径）；
 * enriched 缺失 → 空 rows / 空 tiers（优雅降级，不 500）。change_pct 等指标列
 * 经 {@link ScreenerMarketView}（golden 同一路径）计算，null 保留不补零。
 */
@Component
public class ScreenerMarketQryExe {

    private final ParquetEnrichedRepository enrichedRepository;
    private final ScreenerMarketView marketView;

    public ScreenerMarketQryExe(ParquetEnrichedRepository enrichedRepository,
                                ScreenerMarketView marketView) {
        this.enrichedRepository = enrichedRepository;
        this.marketView = marketView;
    }

    /** GET /market-snapshot：{as_of, rows}（rows 按 symbol 升序）。 */
    public Map<String, Object> snapshot(LocalDate asOf) {
        LocalDate day = asOf != null ? asOf : enrichedRepository.latestPartitionDate();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as_of", day == null ? null : day.toString());
        List<Map<String, Object>> rows = new ArrayList<>();
        if (day != null) {
            for (var bar : dayBars(day).values()) {
                rows.add(ScreenerRows.row(bar.symbol(), bar));
            }
        }
        body.put("rows", rows);
        return body;
    }

    /**
     * GET /limit-ladder：连板梯队。direction=down 时按 consecutive_limit_downs
     * 分层（默认 up）；tiers 按 boards 降序、层内按 symbol 升序；
     * counts（up/down 双向计数）恒输出。请求 ext_columns 附加到层内 stock 行
     * （仅覆盖 {@link ScreenerFields} 支持列，未知列忽略）。
     */
    public Map<String, Object> limitLadder(LocalDate asOf, String direction, List<String> extColumns) {
        boolean down = parseDirection(direction);
        LocalDate day = asOf != null ? asOf : enrichedRepository.latestPartitionDate();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as_of", day == null ? null : day.toString());

        List<Map<String, Object>> tiers = new ArrayList<>();
        int up = 0;
        int downCount = 0;
        if (day != null) {
            Map<Integer, Map<String, List<Map<String, Object>>>> grouped = new TreeMap<>();
            for (var bar : dayBars(day).values()) {
                int boards = (int) (down
                        ? bar.consecutiveLimitDowns()
                        : bar.consecutiveLimitUps());
                if (bar.consecutiveLimitUps() > 0) {
                    up++;
                }
                if (bar.consecutiveLimitDowns() > 0) {
                    downCount++;
                }
                if (boards <= 0) {
                    continue;
                }
                Map<String, Object> stock = ladderStock(bar, extColumns);
                grouped.computeIfAbsent(boards, k -> new TreeMap<>())
                        .computeIfAbsent(bar.symbol(), k -> new ArrayList<>())
                        .add(stock);
            }
            // boards 降序出层（TreeMap 键升序 → 逆序遍历），层内 symbol 升序
            List<Integer> boardLevels = new ArrayList<>(grouped.keySet());
            for (int i = boardLevels.size() - 1; i >= 0; i--) {
                Integer boards = boardLevels.get(i);
                List<Map<String, Object>> stocks = new ArrayList<>();
                grouped.get(boards).values().forEach(stocks::addAll);
                Map<String, Object> tier = new LinkedHashMap<>();
                tier.put("boards", boards);
                tier.put("count", stocks.size());
                tier.put("stocks", stocks);
                tiers.add(tier);
            }
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("up", up);
        counts.put("down", downCount);
        body.put("tiers", tiers);
        body.put("counts", counts);
        return body;
    }

    private static boolean parseDirection(String direction) {
        if (direction == null || direction.isBlank() || "up".equals(direction)) {
            return false;
        }
        if ("down".equals(direction)) {
            return true;
        }
        throw new BizException("SCREENER-005",
                "direction must be 'up' or 'down': " + direction);
    }

    /** 梯队 stock 行（LimitLadderStock 契约可用字段子集；status/sealed_* 属 M3）。 */
    private static Map<String, Object> ladderStock(StrategyBar bar, List<String> extColumns) {
        Map<String, Object> stock = new LinkedHashMap<>();
        stock.put("symbol", bar.symbol());
        stock.put("name", null);
        stock.put("close", bar.close());
        stock.put("change_pct", bar.changePct());
        stock.put("consecutive_limit_ups", bar.consecutiveLimitUps());
        stock.put("consecutive_limit_downs", bar.consecutiveLimitDowns());
        if (extColumns != null) {
            for (String column : extColumns) {
                ScreenerRows.putExt(stock, bar, column);
            }
        }
        return stock;
    }

    /** as_of 日全标的 bar（symbol 升序；指标经窗口回看计算，当日无行的不出）。 */
    private Map<String, StrategyBar> dayBars(LocalDate day) {
        Map<String, List<StrategyBar>> windows = marketView.loadAllWindows(day);
        Map<String, StrategyBar> bars = new TreeMap<>();
        for (Map.Entry<String, List<StrategyBar>> e : windows.entrySet()) {
            StrategyWindow window = ScreenerMarketView.prefixWindow(e.getKey(), e.getValue(), day);
            if (!window.isEmpty() && window.latest().date().equals(day)) {
                bars.put(e.getKey(), window.latest());
            }
        }
        return bars;
    }
}
