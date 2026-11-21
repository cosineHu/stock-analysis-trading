package com.cosine.stock.app.market.executor;

import com.cosine.stock.app.common.TtlMemo;
import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.app.heatmap.HeatmapQryExe;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.TrendBasicIndicatorCalculator;
import com.cosine.stock.domain.indicator.TrendBasicIndicators;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 个股详情聚合（参考「行情小助手」/stock/detail 面，用户目标 2026-09-13；
 * 设计 .scratch/stock-detail-groups/design.md）：快照 + 技术指标 + 所属概念热度
 * 单请求聚合。数据面全部本地真实（enriched/kline_index/instruments/ext_data/
 * heatmap fuyao）；资金流向/机构持仓/公告资讯走东财外呼，失败/无数据时
 * available=false + note 如实，绝不补零造数（ADR-0003）。
 *
 * <p>M45：三个东财外呼按 symbol 做 TTL 备忘（默认 300s；机构持仓季度更新、
 * 公告日更，重复轮询无需反复打上游）——降级视图同样入缓存（loader 内已消化
 * 为 note），防上游抖动时缓存击穿反复外呼。TTL 经 @Value 可配（测试置 0
 * 关缓存保 mock 语义）。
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
    private final FuyaoClient fuyao;
    private final FuyaoKeyResolver fuyaoKeys;
    private final EastmoneyClient eastmoney;
    private final Clock clock;
    private final TtlMemo.Keyed<String, Map<String, Object>> fundFlowMemo;
    private final TtlMemo.Keyed<String, Map<String, Object>> institutionMemo;
    private final TtlMemo.Keyed<String, Map<String, Object>> newsMemo;

    @Autowired
    public StockDetailQryExe(ParquetEnrichedRepository enrichedRepository,
                             ParquetKlineRepository klineRepository,
                             ParquetInstrumentsRepository instruments,
                             ExtDataStore extDataStore,
                             HeatmapQryExe heatmap,
                             FuyaoClient fuyao,
                             FuyaoKeyResolver fuyaoKeys,
                             EastmoneyClient eastmoney,
                             @Value("${app.stock-detail.eastmoney-cache-ttl-sec:300}") long eastmoneyTtlSec,
                             Clock clock) {
        this.enrichedRepository = enrichedRepository;
        this.klineRepository = klineRepository;
        this.instruments = instruments;
        this.extDataStore = extDataStore;
        this.heatmap = heatmap;
        this.fuyao = fuyao;
        this.fuyaoKeys = fuyaoKeys;
        this.eastmoney = eastmoney;
        this.clock = clock;
        long ttl = eastmoneyTtlSec * 1000L;
        this.fundFlowMemo = new TtlMemo.Keyed<>(ttl, clock, 512);
        this.institutionMemo = new TtlMemo.Keyed<>(ttl, clock, 512);
        this.newsMemo = new TtlMemo.Keyed<>(ttl, clock, 512);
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
        List<Map<String, Object>> concepts = conceptsWithHeat(thscode, latest);
        body.put("concepts", concepts);
        body.put("market_position", marketPosition(concepts));

        // ── 未接通区块（无真实数据源，诚实注记；候选票在案） ──
        putUnavailableBlocks(body);
        return body;
    }

    /** 区块装配：财务/估值/分红=fuyao（endpoints-financials.md §4/§1、
     *  endpoints-valuations.md §1、endpoints-prices.md §3）；资金流向/机构持仓/
     *  个股资讯=fuyao 全量 59 端点确认无源（2026-09-14 capabilities 权威复核）→
     *  接东财公开端点（EastmoneyClient 实测留证，用户目标 2026-09-14），失败
     *  降级 available=false 如实注记（同款零编造语义）。 */
    private void putUnavailableBlocks(Map<String, Object> body) {
        String symbol = body.get("symbol").toString();
        // M45：三个东财外呼按 symbol TTL 备忘（降级 note 同样入缓存防击穿）
        body.put("fund_flow", fundFlowMemo.get(symbol, k -> fundFlow(k)));
        body.put("institution", institutionMemo.get(symbol, k -> institution(k)));
        body.put("news", newsMemo.get(symbol, k -> news(k)));
        body.put("finance", finance(symbol));
        body.put("valuation", valuation(symbol));
        body.put("dividends", dividends(symbol));
    }

    // ── 资金流向区块（东财 push2his fflow daykline，最新一日+5 日主力合计） ──

    private Map<String, Object> fundFlow(String thscode) {
        List<EastmoneyClient.FlowDay> days;
        try {
            days = eastmoney.capitalFlow(thscode, 5);
        } catch (RuntimeException e) {
            days = null;
        }
        if (days == null || days.isEmpty()) {
            return unavailableFinance("东财资金流暂不可用（网络/上游失败）——不臆造");
        }
        var latest = days.get(days.size() - 1);
        double mainSum = days.stream()
                .map(FlowDay -> FlowDay.mainNet()).filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue).sum();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", true);
        out.put("trade_date", latest.date());
        out.put("main_net", latest.mainNet());
        out.put("main_net_ratio", latest.mainNetRatio());
        out.put("super_large_net", latest.superLargeNet());
        out.put("large_net", latest.largeNet());
        out.put("medium_net", latest.mediumNet());
        out.put("small_net", latest.smallNet());
        out.put("close", latest.close());
        out.put("change_pct", latest.changePct());
        out.put("main_net_5d", Math.round(mainSum * 100.0) / 100.0);
        out.put("days", days.size());
        return out;
    }

    // ── 机构持仓区块（东财 datacenter 十大流通股东中的机构，最新报告期） ──

    private Map<String, Object> institution(String thscode) {
        List<EastmoneyClient.OrgHolder> holders;
        try {
            holders = eastmoney.orgHoldings(thscode);
        } catch (RuntimeException e) {
            holders = null;
        }
        if (holders == null) {
            return unavailableFinance("东财机构持仓暂不可用（网络/上游失败）——不臆造");
        }
        if (holders.isEmpty()) {
            return unavailableFinance("最新报告期无机构持仓记录（十大流通股东全为个人）");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        double ratioSum = 0;
        for (var h : holders) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", h.name());
            row.put("org_type", h.orgType());
            row.put("free_ratio_pct", h.freeRatioPct());
            row.put("hold_value", h.holdValue());
            row.put("change_type", h.changeType());
            rows.add(row);
            if (h.freeRatioPct() != null) {
                ratioSum += h.freeRatioPct();
            }
        }
        rows.sort(Comparator.comparing(
                (Map<String, Object> r) -> (Double) r.getOrDefault("free_ratio_pct", 0.0),
                Comparator.reverseOrder()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", true);
        out.put("report_date", holders.get(0).reportDate());
        out.put("holders", rows);
        out.put("count", rows.size());
        out.put("free_ratio_sum", Math.round(ratioSum * 10000.0) / 10000.0);
        return out;
    }

    // ── 最新资讯区块（东财个股公告列表 top 8） ──

    private Map<String, Object> news(String thscode) {
        List<EastmoneyClient.AnnItem> items;
        try {
            items = eastmoney.announcements(thscode, 8);
        } catch (RuntimeException e) {
            items = null;
        }
        if (items == null || items.isEmpty()) {
            return unavailableFinance("东财公告暂不可用（网络/上游失败/无公告）——不臆造");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("title", item.title());
            row.put("notice_date", item.noticeDate());
            row.put("art_code", item.artCode());
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", true);
        out.put("items", rows);
        return out;
    }

    // ── 估值区块（fuyao endpoints-valuations.md §1 快照五项） ──

    /**
     * 估值区块：PE-TTM/PE-MRQ/PB/PS/PC 五项。允许 null/负数（契约避错要点：
     * 不补零不取绝对值）；无 key/上游失败 → available=false 降级注记。
     */
    private Map<String, Object> valuation(String thscode) {
        Optional<String> key = fuyaoKeys.resolveForCurrentUser().optional();
        if (key.isEmpty()) {
            return unavailableFinance("未配置 fuyao 密钥——估值区块降级");
        }
        try {
            Optional<JsonNode> data =
                    fuyao.valuationsSnapshot(key.get(), List.of(thscode));
            JsonNode item = data.map(n -> n.path("item")).orElse(null);
            if (item == null || !item.isArray() || item.isEmpty()) {
                return unavailableFinance("上游无估值快照行");
            }
            JsonNode first = item.get(0);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", true);
            out.put("pe_ttm", numberOrNull(first, "pe_ttm"));
            out.put("pe_mrq", numberOrNull(first, "pe_mrq"));
            out.put("pb_mrq", numberOrNull(first, "pb_mrq"));
            out.put("ps_ttm", numberOrNull(first, "ps_ttm"));
            out.put("pcf_ttm", numberOrNull(first, "pcf_ttm"));
            return out;
        } catch (RuntimeException e) {
            return unavailableFinance("上游估值调用失败——降级空态");
        }
    }

    // ── 分红送股区块（fuyao endpoints-prices.md §3 复权因子事件流） ──

    /** 详情页展示的事件条数（事件流降序取前 N）。 */
    static final int DIVIDEND_LIMIT = 8;

    /**
     * 分红送股区块：复权因子事件流前 {@value DIVIDEND_LIMIT} 条（除权日降序）。
     * 契约避错要点：响应无 event_type——dividend_per_share>0=现金分红、
     * per_share_bonus>0=送股，按数值隐式判定不臆造第三类。
     */
    private Map<String, Object> dividends(String thscode) {
        Optional<String> key = fuyaoKeys.resolveForCurrentUser().optional();
        if (key.isEmpty()) {
            return unavailableFinance("未配置 fuyao 密钥——分红区块降级");
        }
        try {
            Optional<JsonNode> data =
                    fuyao.adjustmentFactors(key.get(), thscode, null, null);
            JsonNode item = data.map(n -> n.path("item")).orElse(null);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", true);
            List<Map<String, Object>> events = new ArrayList<>();
            if (item != null && item.isArray()) {
                for (JsonNode ev : item) {
                    if (events.size() >= DIVIDEND_LIMIT) {
                        break;
                    }
                    Double dps = ev.path("dividend_per_share").isNumber()
                            ? ev.path("dividend_per_share").asDouble() : null;
                    Double bonus = ev.path("per_share_bonus").isNumber()
                            ? ev.path("per_share_bonus").asDouble() : null;
                    if ((dps == null || dps <= 0) && (bonus == null || bonus <= 0)) {
                        continue;   // 纯复权行（非分红/送股）不展示
                    }
                    long exMs = ev.path("ex_date_ms").asLong(0);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ex_date", exMs == 0 ? null
                            : Instant.ofEpochMilli(exMs)
                                    .atZone(ZoneId.of("Asia/Shanghai")).toLocalDate()
                                    .toString());
                    if (dps != null && dps > 0) {
                        row.put("dividend_per_share", dps);
                    }
                    if (bonus != null && bonus > 0) {
                        row.put("per_share_bonus", bonus);
                    }
                    events.add(row);
                }
            }
            out.put("events", events);
            return out;
        } catch (RuntimeException e) {
            return unavailableFinance("上游分红事件调用失败——降级空态");
        }
    }

    private static Double numberOrNull(JsonNode node, String field) {
        return node.path(field).isNumber() ? node.path(field).asDouble() : null;
    }

    // ── 财务区块（fuyao endpoints-financials.md §4 指标 + §1 利润表摘要） ──

    /** 五维能力中文标签（abilities[] 固定序，契约避错要点：按数组遍历）。 */
    private static final Map<String, String> ABILITY_LABELS = Map.of(
            "growth", "成长能力",
            "profitability", "盈利能力",
            "solvency", "偿债能力",
            "operation", "运营能力",
            "cash-flow", "现金流");

    /** 常用指标 id 中文标签（实探 2026-2 全集；未收录 id 回退原文）。 */
    private static final Map<String, String> INDICATOR_LABELS = Map.ofEntries(
            Map.entry("calculate_operating_income_yoy_growth_ratio", "营收同比"),
            Map.entry("calculate_operating_profit_yoy_growth_ratio", "营业利润同比"),
            Map.entry("total_assets_growth_ratio", "总资产同比"),
            Map.entry("fixed_asset_invest_expansion_ratio", "固定资产投资扩张"),
            Map.entry("calculate_parent_holder_net_profit_yoy_growth_ratio", "归母净利同比"),
            Map.entry("total_assets_net_ratio", "总资产净利率"),
            Map.entry("index_deduct_weighted_avg_roe", "扣非加权ROE"),
            Map.entry("sale_gross_margin", "销售毛利率"),
            Map.entry("sale_net_interest_ratio", "销售净利率"),
            Map.entry("index_weighted_avg_roe", "加权ROE"),
            Map.entry("current_ratio", "流动比率"),
            Map.entry("cash_ratio", "现金比率"),
            Map.entry("quick_ratio", "速动比率"),
            Map.entry("earned_interest_multiple", "利息保障倍数"),
            Map.entry("assets_debt_ratio", "资产负债率"),
            Map.entry("total_assets_turnover_ratio", "总资产周转率"),
            Map.entry("inventory_turnover_ratio", "存货周转率"),
            Map.entry("long_term_debt_equity_ratio", "长期负债权益比"),
            Map.entry("current_assets_turnover_ratio", "流动资产周转率"),
            Map.entry("receive_account_turnover_ratio", "应收账款周转率"),
            Map.entry("net_profit_cash_content", "净利润现金含量"),
            Map.entry("cash_operating_index", "经营现金指数"),
            Map.entry("operating_cash_flow_net_divide_income", "经营净现金流/营收"),
            Map.entry("cash_meet_invest_ratio", "现金满足投资比"));

    /**
     * 财务区块：fuyao 财务指标（五维）+ 利润表摘要（最新一期营收/归母/EPS）。
     * 报告期从当季往前最多回溯 8 季（N=当前季→1→4→3 循环），全空 = available=false
     * 如实；无 key（匿名公共面走系统通道）/上游失败 → degraded 注记。
     */
    private Map<String, Object> finance(String thscode) {
        Optional<String> key = fuyaoKeys.resolveForCurrentUser().optional();
        if (key.isEmpty()) {
            return unavailableFinance("未配置 fuyao 密钥（用户/系统通道均无）——财务区块降级");
        }
        try {
            JsonNode abilities = null;
            String report = null;
            for (String candidate : recentDisclosedReports(8)) {
                Optional<JsonNode> data =
                        fuyao.financialIndicators(key.get(), thscode, candidate);
                if (data.isPresent() && data.get().path("abilities").isArray()
                        && data.get().path("abilities").size() > 0) {
                    abilities = data.get().path("abilities");
                    report = candidate;
                    break;
                }
            }
            if (abilities == null) {
                return unavailableFinance("上游无可用报告期财务指标（近 8 季均未披露）");
            }
            List<Map<String, Object>> groups = new ArrayList<>();
            for (JsonNode ab : abilities) {
                String ability = ab.path("ability").asText("");
                List<Map<String, Object>> items = new ArrayList<>();
                for (JsonNode ind : ab.path("indicators")) {
                    String id = ind.path("index_id").asText("");
                    String value = ind.path("value").isMissingNode() || ind.path("value").isNull()
                            ? null : ind.path("value").asText();
                    if (value != null) {
                        items.add(Map.of(
                                "label", INDICATOR_LABELS.getOrDefault(id, id),
                                "value", value));
                    }
                }
                if (!items.isEmpty()) {
                    groups.add(Map.of(
                            "key", ability,
                            "label", ABILITY_LABELS.getOrDefault(ability, ability),
                            "items", items));
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", true);
            out.put("report", report);
            out.put("groups", groups);
            // 利润表摘要（最新一期；失败容错——指标为主体）
            try {
                Optional<JsonNode> inc =
                        fuyao.incomeStatements(key.get(), thscode, "annual", 1);
                JsonNode item = inc.map(n -> n.path("item")).orElse(null);
                if (item != null && item.isArray() && item.size() > 0) {
                    JsonNode first = item.get(0);
                    Map<String, Object> income = new LinkedHashMap<>();
                    income.put("operating_income", first.path("operating_income").isNumber()
                            ? first.path("operating_income").asDouble() : null);
                    income.put("parent_holder_net_profit", first.path("parent_holder_net_profit")
                            .isNumber() ? first.path("parent_holder_net_profit").asDouble() : null);
                    income.put("basic_eps", first.path("basic_eps").isNumber()
                            ? first.path("basic_eps").asDouble() : null);
                    income.put("period_end_ms", first.path("period_end_ms").asLong(0) == 0
                            ? null : first.path("period_end_ms").asLong());
                    out.put("income", income);
                }
            } catch (RuntimeException incError) {
                out.put("income", null);   // 利润表摘要失败不影响指标主体
            }
            return out;
        } catch (RuntimeException e) {
            return unavailableFinance("上游财务调用失败——降级空态");
        }
    }

    /**
     * 已过披露窗口的报告期候选（YYYY-N 降序，最多 count 个）：报告期末 + 约 135 天
     * 披露期（季报 4/30、中报 8/31、三季报 10/31、年报次年 4/30 的包络）已过才算
     * 候选——未来期探测会命中上游 5003 可重试错误，白耗退避重试还遮蔽真实数据。
     */
    private static List<String> recentDisclosedReports(int count) {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        List<String> out = new ArrayList<>();
        int year = today.getYear();
        int quarter = (today.getMonthValue() + 2) / 3;   // 当季（9月→3）
        while (out.size() < count && year > 2000) {
            LocalDate periodEnd = LocalDate.of(year, quarter * 3, 1)
                    .plusMonths(1).minusDays(1);
            // 披露截止（真实法规口径）：一季报 4/30、中报 8/31、三季报 10/31、年报次年 4/30
            LocalDate deadline = switch (quarter) {
                case 1 -> LocalDate.of(year, 4, 30);
                case 2 -> LocalDate.of(year, 8, 31);
                case 3 -> LocalDate.of(year, 10, 31);
                default -> LocalDate.of(year + 1, 4, 30);
            };
            if (!today.isBefore(deadline)) {
                out.add(year + "-" + quarter);
            }
            quarter--;
            if (quarter == 0) {
                quarter = 4;
                year--;
            }
        }
        return out;
    }

    private static Map<String, Object> unavailableFinance(String note) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", false);
        out.put("note", note);
        return out;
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
                item.put("phase", phaseFromChange(heat));
                out.add(item);
            }
        }
        out.sort(Comparator.comparing(m -> (Double) m.getOrDefault("change_pct", Double.NEGATIVE_INFINITY),
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    /**
     * 个股板块位置（吸收改进项 06，DSA market_structure_service 移植）：主题材 =
     * 所属概念中热度榜第一个有涨跌者（rank=涨幅降序名次），phase 从涨幅推——
     * ≥3 accelerating（加速）/ >0 warming（升温）/ ≤0 cooling（退潮）/ null unknown
     * （DSA _phase_from_change 权威阈值）。stock_role（leader/follower）需热点成分
     * 与龙头名单数据源（fuyao 59 端点无此能力）——诚实 unknown + 注记，不臆造。
     */
    private Map<String, Object> marketPosition(List<Map<String, Object>> concepts) {
        Map<String, Object> primary = null;
        int rank = 0;
        for (Map<String, Object> c : concepts) {
            rank++;
            if (c.get("change_pct") != null) {
                primary = new LinkedHashMap<>();
                primary.put("name", c.get("name"));
                primary.put("change_pct", c.get("change_pct"));
                primary.put("phase", c.get("phase"));
                primary.put("rank", rank);
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", primary != null);
        out.put("primary_theme", primary);
        out.put("stock_role", "unknown");
        out.put("note", "龙头/热点成分名单无数据源（leader/follower 不臆造）");
        return out;
    }

    /** DSA _phase_from_change 权威阈值：≥3 加速 / >0 升温 / ≤0 退潮 / null unknown。 */
    static String phaseFromChange(Double changePct) {
        if (changePct == null) {
            return "unknown";
        }
        if (changePct >= 3) {
            return "accelerating";
        }
        return changePct > 0 ? "warming" : "cooling";
    }

    private static String stripSuffix(String thscode) {
        int dot = thscode.indexOf('.');
        return dot > 0 ? thscode.substring(0, dot) : thscode;
    }

    private static Double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
