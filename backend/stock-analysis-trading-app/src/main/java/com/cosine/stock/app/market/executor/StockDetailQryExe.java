package com.cosine.stock.app.market.executor;

import com.cosine.stock.app.heatmap.HeatmapQryExe;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicatorCalculator;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;

/**
 * 个股详情聚合（参考「行情小助手」/stock/detail 面，用户目标 2026-09-13；
 * 设计 .scratch/stock-detail-groups/design.md）：快照 + 技术指标 + 所属概念热度
 * 单请求聚合。数据面全部本地真实（enriched/kline_index/instruments/ext_data/
 * heatmap fuyao）；**资金流向/机构持仓/公告资讯/财务四区块无已接数据源——
 * available=false + note 如实，绝不补零造数**（ADR-0003）。
 *
 * <p>口径：快照与涨跌 = enriched 最新分区（前复权收对前日分区前复权收，与
 * OverviewQryExe 同链）；指标 = kline 原始日K {@link TrendBasicIndicatorCalculator}
 * （MA5-60/volMa5/量比5d）；概念热度 = ext_data 所属概念 ∩ heatmap concept
 * （THS 概念指数当日涨跌，fuyao 口径）按名称连接，未命中概念如实 null。
 */
@Component
public class StockDetailQryExe {

    /** 指标窗口回看交易日数（MA60 需要 ≥60 根 + 缓冲）。 */
    static final int INDICATOR_WINDOW_DAYS = 260;

    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetKlineRepository klineRepository;
    private final ParquetInstrumentsRepository instruments;
    private final ExtDataStore extDataStore;
    private final HeatmapQryExe heatmap;

    public StockDetailQryExe(ParquetEnrichedRepository enrichedRepository,
                             ParquetKlineRepository klineRepository,
                             ParquetInstrumentsRepository instruments,
                             ExtDataStore extDataStore,
                             HeatmapQryExe heatmap) {
        this.enrichedRepository = enrichedRepository;
        this.klineRepository = klineRepository;
        this.instruments = instruments;
        this.extDataStore = extDataStore;
        this.heatmap = heatmap;
    }

    /** 未接通区块的诚实占位（available=false + 原因注记；绝不补零）。 */
    public record Unavailable(boolean available, String note) {
    }

    public Map<String, Object> detail(String symbolRaw) {
        String thscode = Thscode.normalize(symbolRaw);
        LocalDate latest = enrichedRepository.latestPartitionDate();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", thscode);
        body.put("name", instruments.namesBySymbol(List.of(thscode))
                .getOrDefault(thscode, thscode));
        if (latest == null) {
            body.put("available", false);
            body.put("note", "本地无 enriched 分区（盘后管道未运行）");
            putUnavailableBlocks(body);
            return body;
        }
        body.put("available", true);
        body.put("trade_date", latest.toString());

        // ── 快照 + 连板：最近两根 enriched（涨跌 = 前复权收对前日收） ──
        List<EnrichedRow> recent = enrichedRepository.readDaily(thscode, 2);
        EnrichedRow last = recent.isEmpty() ? null : recent.get(recent.size() - 1);
        Double prevClose = recent.size() >= 2 ? recent.get(recent.size() - 2).close() : null;
        if (last == null) {
            body.put("available", false);
            body.put("note", "该标的无 enriched 行（未覆盖/停牌/代码有误）");
            putUnavailableBlocks(body);
            return body;
        }
        Double changePct = prevClose != null && prevClose != 0
                ? round4((last.close() - prevClose) / prevClose * 100) : null;
        Map<String, Object> quote = new LinkedHashMap<>();
        quote.put("close", last.close());
        quote.put("prev_close", prevClose);
        quote.put("change_pct", changePct);
        quote.put("open", last.open());
        quote.put("high", last.high());
        quote.put("low", last.low());
        quote.put("volume", last.volume());
        quote.put("amount", last.amount());
        quote.put("turnover_rate", last.turnoverRate());
        quote.put("trade_date", last.date().toString());
        body.put("quote", quote);

        // ── 技术指标：kline 全历史窗口 → MA5-60/volMa5/量比5d ──
        List<TrendBasicIndicators> series = TrendBasicIndicatorCalculator.compute(
                klineRepository.readDaily(thscode, INDICATOR_WINDOW_DAYS));
        Map<String, Object> indicators = new LinkedHashMap<>();
        if (!series.isEmpty()) {
            TrendBasicIndicators ti = series.get(series.size() - 1);
            indicators.put("ma5", ti.ma5());
            indicators.put("ma10", ti.ma10());
            indicators.put("ma20", ti.ma20());
            indicators.put("ma30", ti.ma30());
            indicators.put("ma60", ti.ma60());
            indicators.put("vol_ma5", ti.volMa5());
            indicators.put("vol_ratio_5d", ti.volRatio5d());
        }
        indicators.put("limit_up_streak", last.consecutiveLimitUps());
        indicators.put("limit_down_streak", last.consecutiveLimitDowns());
        body.put("indicators", indicators);

        // ── 所属概念热度：ext_data 概念 ∩ heatmap concept（THS 指数涨跌口径） ──
        body.put("concepts", conceptsWithHeat(thscode, latest));

        // ── 未接通区块（无真实数据源，诚实注记；候选票在案） ──
        putUnavailableBlocks(body);
        return body;
    }

    /** 四个未接通区块（无真实数据源；available=false + 注记，绝不补零造数）。 */
    private static void putUnavailableBlocks(Map<String, Object> body) {
        body.put("finance", new Unavailable(false,
                "财务数据源未接通（fuyao 财务指标端点候选票，接通后自动点亮）"));
        body.put("fund_flow", new Unavailable(false,
                "个股资金流向暂无真实数据源——不臆造"));
        body.put("institution", new Unavailable(false,
                "机构持仓暂无真实数据源——不臆造"));
        body.put("news", new Unavailable(false,
                "个股公告/资讯面未接通（东财公告端点候选票）"));
    }

    /**
     * 所属概念热度：ext_gn_ths 该股所属概念（分隔符拆分）∩ heatmap concept
     * （THS 概念指数 change_pct），按当日涨幅降序；未命中 heatmap 的概念
     * change_pct=null 如实尾部。ext 缺失 → 空清单（不造概念）。
     */
    private List<Map<String, Object>> conceptsWithHeat(String thscode, LocalDate latest) {
        var heatByName = new LinkedHashMap<String, Double>();
        try {
            HeatmapQryExe.HeatmapView view = heatmap.sectors("concept");
            if (!view.degraded()) {
                for (HeatmapQryExe.SectorView s : view.sectors()) {
                    heatByName.putIfAbsent(s.name(), s.changePct());
                }
            }
        } catch (RuntimeException e) {
            // 热力面失败不阻断详情：概念热度列如实 null（不造数）
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Optional<ExtDataStore.ExtConfigData> config = extDataStore.list().stream()
                .filter(c -> "ext_gn_ths".equals(c.id()))
                .findFirst();
        if (config.isEmpty()) {
            return out;
        }
        for (Map<String, Object> row : extDataStore.readSnapshotRows(config.get().id())) {
            Object code = row.get("股票代码");
            if (code == null || !String.valueOf(code).contains(stripSuffix(thscode))) {
                continue;
            }
            String concepts = String.valueOf(row.getOrDefault("所属概念", ""));
            for (String c : concepts.split("[、，,；;|/\\s-]+")) {
                if (c.isBlank()) {
                    continue;
                }
                Double heat = heatByName.get(c);
                boolean dup = out.stream().anyMatch(m -> m.get("name").equals(c));
                if (dup) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", c);
                item.put("change_pct", heat);
                out.add(item);
            }
        }
        out.sort(Comparator.comparing(m -> (Double) m.getOrDefault("change_pct", Double.NEGATIVE_INFINITY),
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    private static String stripSuffix(String thscode) {
        int dot = thscode.indexOf('.');
        return dot > 0 ? thscode.substring(0, dot) : thscode;
    }

    private static Double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
