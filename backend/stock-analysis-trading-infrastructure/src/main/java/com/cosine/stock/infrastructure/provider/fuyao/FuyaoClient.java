package com.cosine.stock.infrastructure.provider.fuyao;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.util.UriBuilder;

/**
 * Fuyao（同花顺金融数据服务）REST 客户端（票11）。
 * 契约对齐 docs/api/：信封 {code, message, request_id, data}，鉴权头 X-api-key，
 * HTTP 200 不代表业务成功（先查 code）。fuyao 为动态限流，客户端不做本地限速。
 *
 * <p>错误码策略（README.md 错误矩阵，固化于 {@link FuyaoException}）：
 * <ul>
 *   <li>4001 / 5xxx / 网络错误：指数退避（500ms × 2^n）重试，最多 3 次尝试；</li>
 *   <li>1xxx / 2xxx：调用方错误，单次调用直接抛出，零重试；</li>
 *   <li>3002：返回 Optional.empty（未就绪语义），绝不补零、绝不以 null 冒充空结果。</li>
 * </ul>
 *
 * <p>契约陷阱的类型层固化：时间参数毫秒/日期两形态互斥（{@link TsMillis}），
 * limit/offset 与 page/size 两分页模型互斥（{@link LimitOffset}/{@link PageSize}）。
 * 返回原始 data 节点，null 字段原样透传（null=未披露，禁止补零）。
 */
public class FuyaoClient {

    /** §12.11：4001 指数退避重试 ≤3 次（含首次调用共 4 次尝试）。 */
    static final int MAX_ATTEMPTS = 4;
    static final Duration BASE_BACKOFF = Duration.ofMillis(500);

    /** 复权方式（historical 端点 adjust 参数）。 */
    public enum Adjust { NONE("none"), FORWARD("forward"), BACKWARD("backward");

        private final String wire;

        Adjust(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }
    }

    private final WebClient webClient;
    private final Sleeper sleeper;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public FuyaoClient(WebClient webClient, Sleeper sleeper) {
        this.webClient = webClient;
        this.sleeper = sleeper;
    }

    /** dump 通道类型（endpoints-market-dumps.md：/api/dump/market-dumps/{type}/download-url）。 */
    public enum DumpType {
        DAILY_K("daily-k"), DAILY_K_10D("daily-k-10d"), ADJUSTMENT_FACTORS("adjustment-factors");

        private final String wire;

        DumpType(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** 预签名下载 URL（时效约 5 分钟，即取即用，禁止缓存/跨天复用）。 */
    public record PresignedDump(String url, Instant expiresAt) {
    }

    /**
     * 全市场 dump 预签名 URL（endpoints-market-dumps.md）：
     * GET /api/dump/market-dumps/{type}/download-url。
     * code 4040（数据尚未就绪）→ Optional.empty；URL 有效期约 5 分钟。
     */
    public Optional<PresignedDump> presignedDumpUrl(String apiKey, DumpType type) {
        return get(apiKey, uri -> uri.path("/api/dump/market-dumps/" + type.wire() + "/download-url"))
                .map(data -> new PresignedDump(
                        data.path("presigned_url").asText(),
                        parseInstant(data.path("presigned_url_expires_at").asText(null))));
    }

    private static Instant parseInstant(String iso) {
        return iso == null || iso.isBlank() ? null : Instant.parse(iso);
    }

    /**
     * 历史日K（endpoints-prices.md §2）：GET /api/a-share/prices/historical，
     * 单标的、时间窗 ≤10 年、毫秒时间戳。3002 未就绪 → empty。
     */
    public Optional<JsonNode> historicalDailyKline(String apiKey, String thscode,
                                                   TsMillis start, TsMillis end, Adjust adjust) {
        return get(apiKey, uri -> uri.path("/api/a-share/prices/historical")
                .queryParam("thscode", thscode)
                .queryParam("interval", "1d")
                .queryParam("start", start.value())
                .queryParam("end", end.value())
                .queryParam("adjust", adjust.wire()));
    }

    /**
     * 交易日历（endpoints-calendar.md）：GET /api/a-share/calendar/trading-days，
     * 近一年交易日序列，item[] 升序；非交易日不在列表中属正常行为。
     */
    public Optional<JsonNode> tradingDays(String apiKey) {
        return get(apiKey, uri -> uri.path("/api/a-share/calendar/trading-days"));
    }

    /**
     * 短线风向标竞价基准（endpoints-auction.md §2，票 M8-01）：
     * GET /api/a-share/auction/short-term-benchmark——指定日期的竞价基准；
     * 缺省=当日。竞价窗口（09:15-09:30）外/当日未生成 → 上游空 data，
     * 本方法如实 empty（事件日历的 benchmark_today 据此标注 unavailable）。
     */
    public Optional<JsonNode> shortTermBenchmark(String apiKey) {
        return get(apiKey, uri -> uri.path("/api/a-share/auction/short-term-benchmark"));
    }

    /**
     * 短线风向标-指定日期形（复盘页 auction-benchmark）：支持一年内历史日期；
     * 显式传非交易日不自动回退（code=1002 caller error，由调用方做交易日回退）。
     * data 容器 {date, date_ms, item[]}，item 行 {thscode, ticker, name,
     * auction_pct(百分数原值), tags[]}，每日约 5~6 只。
     */
    public Optional<JsonNode> shortTermBenchmark(String apiKey, LocalDate date) {
        return get(apiKey, uri -> {
            uri.path("/api/a-share/auction/short-term-benchmark");
            if (date != null) {
                uri.queryParam("date", date.toString());
            }
        });
    }

    /**
     * 龙虎榜榜单（endpoints-dragon-tiger.md，复盘页 dragon-tiger 三榜聚合源）：
     * GET /api/a-share/special-data/dragon-tiger-list。board_type: all|org|hot_money；
     * date=YYYY-MM-DD（省略=最近已发布交易日；显式非交易日 code=1002 由调用方回退）。
     * data 容器 {trade_date, count, stock_count, stock_items[], hot_money_items[]}；
     * 退市整理期股/B 股 thscode 可能为 null（ticker 有值，调用方归一）。
     */
    public Optional<JsonNode> dragonTigerList(String apiKey, String boardType,
                                              LocalDate date) {
        return get(apiKey, uri -> {
            uri.path("/api/a-share/special-data/dragon-tiger-list")
                    .queryParam("board_type", boardType);
            if (date != null) {
                uri.queryParam("date", date.toString());
            }
        });
    }

    /**
     * 行情快照-批量模式（endpoints-prices.md §1）：thscodes 显式批量，忽略分页。
     * data.timestamp 语义 = 数据就绪时间（仅作新鲜度判断），批量模式为 null，
     * 客户端原样透传、不造时间。
     */
    public Optional<JsonNode> snapshot(String apiKey, List<String> thscodes) {
        return get(apiKey, uri -> uri.path("/api/a-share/prices/snapshot")
                .queryParam("thscodes", String.join(",", thscodes)));
    }

    /** 行情快照-全市场分页模式：limit/offset（与 page/size 模型类型层互斥）。 */
    public Optional<JsonNode> snapshotAllMarket(String apiKey, LimitOffset page) {
        return get(apiKey, uri -> uri.path("/api/a-share/prices/snapshot")
                .queryParam("limit", page.limit())
                .queryParam("offset", page.offset()));
    }

    /**
     * 复权因子事件流（endpoints-prices.md §3，票14）：
     * GET /api/a-share/corporate-actions/adjustment-factors，单标的（不接受逗号），
     * item[] 按除权日降序。from/to 可空（YYYY-MM-DD）。
     */
    public Optional<JsonNode> adjustmentFactors(String apiKey, String thscode,
                                                String from, String to) {
        return get(apiKey, uri -> {
            uri.path("/api/a-share/corporate-actions/adjustment-factors")
                    .queryParam("thscode", thscode);
            if (from != null && !from.isBlank()) {
                uri.queryParam("from", from);
            }
            if (to != null && !to.isBlank()) {
                uri.queryParam("to", to);
            }
        });
    }

    /**
     * 估值快照-批量（票 M2-08）：GET /api/a-share/valuations/snapshot，thscodes
     * 逗号批量。服务端单次上限 100 只（超出 code=1003 调用方错误零重试）——
     * 批量切分与调用间隔由调用方（ValuationRefreshExe）负责。item 行字段
     * pe_ttm/pe_mrq/pb_mrq/ps_ttm/pcf_ttm 为最新口径，null=未披露原样透传。
     */
    public Optional<JsonNode> valuationsSnapshot(String apiKey, List<String> thscodes) {
        return get(apiKey, uri -> uri.path("/api/a-share/valuations/snapshot")
                .queryParam("thscodes", String.join(",", thscodes)));
    }

    // ---------------- 涨停官方口径四族（票 M3-02，endpoints-special-data/auction.md）----

    /** 竞价快照阶段（endpoints-auction.md §1 stage 参数）：live=竞价实时 / final=竞价终态。 */
    public enum AuctionStage {
        LIVE("live"), FINAL("final");

        private final String wire;

        AuctionStage(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }
    }

    /**
     * 涨停股票池（endpoints-special-data.md §1）：GET /api/a-share/special-data/limit-up-pool，
     * page/size 分页（size 1–200，与 limit/offset 模型类型层互斥）、date_ms=上海零点毫秒
     * （省略=服务器今日，null 不传）。item[] 携 seal_money/continue_day_cnt/limit_up_reason/
     * is_st/is_new 官方封单口径；sort_field/sort_dir 用契约默认值（last_price/desc）不传。
     */
    public Optional<JsonNode> limitUpPool(String apiKey, TsMillis dateMs, PageSize page) {
        return get(apiKey, uri -> {
            uri.path("/api/a-share/special-data/limit-up-pool")
                    .queryParam("page", page.page())
                    .queryParam("size", page.size());
            if (dateMs != null) {
                uri.queryParam("date_ms", dateMs.value());
            }
        });
    }

    /**
     * 涨停炸板股票池（endpoints-special-data.md §11）：GET
     * /api/a-share/special-data/limit-break-pool，分页/date_ms 语义同涨停池；
     * item[] 携 open_times（开板次数）。空集是正常行为，不得以涨停池近似替代。
     */
    public Optional<JsonNode> limitBreakPool(String apiKey, TsMillis dateMs, PageSize page) {
        return get(apiKey, uri -> {
            uri.path("/api/a-share/special-data/limit-break-pool")
                    .queryParam("page", page.page())
                    .queryParam("size", page.size());
            if (dateMs != null) {
                uri.queryParam("date_ms", dateMs.value());
            }
        });
    }

    /**
     * 连板天梯（endpoints-special-data.md §2）：GET
     * /api/a-share/special-data/limit-up-ladder，无入参，固定近 30 交易日矩阵
     * （two_board…seven_over，每股最多 4 只 + seal_nextday，最近交易日 seal_nextday=null）。
     */
    public Optional<JsonNode> limitUpLadder(String apiKey) {
        return get(apiKey, uri -> uri.path("/api/a-share/special-data/limit-up-ladder"));
    }

    /**
     * 集合竞价快照（endpoints-auction.md §1）：GET /api/a-share/auction/snapshot，
     * thscodes 1–100 只逗号分隔（去重前计数，超出 code=1003 调用方错误——
     * 批量切分由调用方负责，同 valuations 约束）、stage=live/final（缺省 final）。
     * data.auction_phase/data_status 标记就绪/停牌状态；item[] 空字段禁止补零。
     */
    public Optional<JsonNode> auctionSnapshot(String apiKey, List<String> thscodes,
                                              AuctionStage stage) {
        return get(apiKey, uri -> uri.path("/api/a-share/auction/snapshot")
                .queryParam("thscodes", String.join(",", thscodes))
                .queryParam("stage", stage.wire()));
    }

    /**
     * 当日个股异动原因-按标的（endpoints-special-data.md §4，票 M3-07）：
     * GET /api/a-share/special-data/anomaly-analysis-stock，thscodes 1–50 个
     * 逗号分隔（上限按去重前计数，超出 code=1003 调用方错误零重试——批量
     * 切分由调用方负责；缺参 code=1001）。item[] 携 stock_name/analysis_content/
     * keyword_list/tag_name；仅当日快照无历史查询面。同文档 §3 的
     * anomaly-analysis-list（全市场扫描）为 REST-only 无分页/过滤消费面，
     * 本仓不接线（按标的族已覆盖告警解释层需求，port-trace 登记声明）。
     */
    public Optional<JsonNode> anomalyAnalysisStock(String apiKey, List<String> thscodes) {
        return get(apiKey, uri -> uri.path("/api/a-share/special-data/anomaly-analysis-stock")
                .queryParam("thscodes", String.join(",", thscodes)));
    }

    // ---------------- 热度数据面三族（票 M4-08，endpoints-special-data.md §5/§6/§8）----

    /** 热榜统计周期（endpoints-special-data.md §5/§6 period 参数）：day=24 小时榜 / hour。 */
    public enum HotListPeriod {
        DAY("day"), HOUR("hour");

        private final String wire;

        HotListPeriod(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }
    }

    /**
     * 热股榜（endpoints-special-data.md §6）：GET
     * /api/a-share/special-data/hot-stock-list，period=day|hour（缺省 day 可不传，
     * 本仓显式传 wire 值避免隐式默认漂移）。data = {timestamp, item[]}，item 7 字段
     * （thscode/ticker/name/rank/heat/rank_change/rank_trend，null 原样透传不补零）。
     * 与飙升榜排名逻辑不同（契约避错要点），两榜数据不得互替。
     */
    public Optional<JsonNode> hotStockList(String apiKey, HotListPeriod period) {
        return get(apiKey, uri -> uri.path("/api/a-share/special-data/hot-stock-list")
                .queryParam("period", period.wire()));
    }

    /**
     * 飙升榜（endpoints-special-data.md §5）：GET
     * /api/a-share/special-data/skyrocket-list，period 语义/响应形状同热股榜。
     */
    public Optional<JsonNode> skyrocketList(String apiKey, HotListPeriod period) {
        return get(apiKey, uri -> uri.path("/api/a-share/special-data/skyrocket-list")
                .queryParam("period", period.wire()));
    }

    /**
     * 个股热榜排名走势（endpoints-special-data.md §8）：GET
     * /api/a-share/special-data/hot-stock-rank-trend，单 thscode（多只属调用方
     * 错误——批量轮询由调用方负责）+ start_date/end_date（YYYY-MM-DD 字符串形态，
     * 与毫秒戳模型类型层区分；区间 ≤1 年，start ≤ end）。某些日期无排名数据属
     * 正常行为，item[] 不补行。
     */
    public Optional<JsonNode> hotStockRankTrend(String apiKey, String thscode,
                                                String startDate, String endDate) {
        return get(apiKey, uri -> uri.path("/api/a-share/special-data/hot-stock-rank-trend")
                .queryParam("thscode", thscode)
                .queryParam("start_date", startDate)
                .queryParam("end_date", endDate));
    }

    // ---------------- THS 板块指数三族（票 M8-03，endpoints-index.md）----

    /**
     * 同花顺指数目录（endpoints-index.md §1）：GET
     * /api/a-share-index/catalog/ths-index-list，queryParam tag 枚举
     * {@code cn_concept / region / tszs / industry}（大小写不敏感，缺省
     * cn_concept）。单 tag 全量返回、无分页（响应可能较大，调用方只保留目标项）。
     * data={timestamp, item[]}，item[] 元素仅 {@code thscode}/{@code name}
     * 两字段（指数维度不暴露纯 ticker，也不含成员数——member_count 需成分端点
     * 逐板块下钻，热力图 MVP 不发该请求风暴）。
     */
    public Optional<JsonNode> thsIndexCatalog(String apiKey, String tag) {
        return get(apiKey, uri -> uri.path("/api/a-share-index/catalog/ths-index-list")
                .queryParam("tag", tag));
    }

    /**
     * 指数成分股（endpoints-index.md §2）：GET
     * /api/a-share-index/constituents/ths-stock-list，queryParam thscode=
     * 单个指数 thscode（.TI 板块或 .SH/.SZ 标准指数，<b>不接受逗号</b>）。
     * data={timestamp, item[]}，item[] 元素 thscode/ticker/name。
     * <p>分页形态以 docs 为准：本端点仅 thscode 一个请求参数，无 limit/offset
     * 也无 page/size（故方法签名无 page 入参）。热力图 MVP 不逐板块调用本端点
     * （fuyao 动态限流，批量优先原则——成分下钻留后续票）。
     */
    public Optional<JsonNode> thsIndexConstituents(String apiKey, String indexCode) {
        return get(apiKey, uri -> uri.path("/api/a-share-index/constituents/ths-stock-list")
                .queryParam("thscode", indexCode));
    }

    /**
     * 指数行情快照-批量模式（endpoints-index.md §3）：GET
     * /api/a-share-index/prices/snapshot，thscodes 逗号分隔批量（<b>必须显式传</b>，
     * 不支持全市场模式，空输入被上游拒绝；limit/offset 仅为签名兼容无实际效果，
     * 不传）。item[] 字段结构与 endpoints-prices.md §1 PriceSnapshotItem 一致
     * （{@code price_change_ratio_pct}=涨跌幅百分比数值，如 1.74=+1.74%）；
     * data.timestamp 批量模式为 null，原样透传不造时间。
     */
    public Optional<JsonNode> thsIndexSnapshot(String apiKey, List<String> indexCodes) {
        return get(apiKey, uri -> uri.path("/api/a-share-index/prices/snapshot")
                .queryParam("thscodes", String.join(",", indexCodes)));
    }

    // ------------------------------------------------------------------

    /**
     * A 股财务指标（endpoints-financials.md §4）：GET /api/a-share/financials/indicators，
     * thscode+report（YYYY-[1-4]）必填。data={thscode, report, abilities[]}——abilities
     * 为<b>数组</b>（growth/profitability/solvency/operation/cash-flow 固定序；契约避错
     * 要点：禁止按对象键访问），每元素 {ability, indicators:[{index_id, value:string|null}]}。
     * 该报告期未披露 → 上游空集，empty 语义交调用方。
     */
    public Optional<JsonNode> financialIndicators(String apiKey, String thscode, String report) {
        return get(apiKey, uri -> uri.path("/api/a-share/financials/indicators")
                .queryParam("thscode", thscode)
                .queryParam("report", report));
    }

    /**
     * 利润表多期（endpoints-financials.md §1）：GET /api/a-share/financials/
     * income-statements，period=annual/quarterly，limit 1-20（最近 N 期模式）。
     * data={timestamp, item[]} 按 period_end_ms 降序（最新在前）；null 字段=
     * 该期未披露不补零。
     */
    public Optional<JsonNode> incomeStatements(String apiKey, String thscode, String period, int limit) {
        return get(apiKey, uri -> uri.path("/api/a-share/financials/income-statements")
                .queryParam("thscode", thscode)
                .queryParam("period", period)
                .queryParam("limit", Math.max(1, Math.min(20, limit))));
    }

    /** 资产负债表多期（endpoints-financials.md §2）：与 incomeStatements 同形，路径不同。 */
    public Optional<JsonNode> balanceSheets(String apiKey, String thscode, String period, int limit) {
        return get(apiKey, uri -> uri.path("/api/a-share/financials/balance-sheets")
                .queryParam("thscode", thscode)
                .queryParam("period", period)
                .queryParam("limit", Math.max(1, Math.min(20, limit))));
    }

    /** 现金流量表多期（endpoints-financials.md §3）：与 incomeStatements 同形，路径不同。 */
    public Optional<JsonNode> cashFlowStatements(String apiKey, String thscode, String period, int limit) {
        return get(apiKey, uri -> uri.path("/api/a-share/financials/cash-flow-statements")
                .queryParam("thscode", thscode)
                .queryParam("period", period)
                .queryParam("limit", Math.max(1, Math.min(20, limit))));
    }

    private Optional<JsonNode> get(String apiKey, Consumer<UriBuilder> uri) {
        WebClient.RequestHeadersSpec<?> spec = webClient.get()
                .uri(uriBuilder -> {
                    uri.accept(uriBuilder);
                    return uriBuilder.build();
                })
                .header("Accept", "application/json");
        if (apiKey != null && !apiKey.isBlank()) {
            spec = spec.header("X-api-key", apiKey);
        }

        int attempt = 0;
        while (true) {
            attempt++;
            Envelope envelope = execute(spec);
            switch (envelope.kind()) {
                case OK -> {
                    return Optional.of(envelope.data);
                }
                case NOT_READY -> {
                    return Optional.empty();
                }
                case CALLER_ERROR -> throw FuyaoException.callerError(
                        envelope.code, envelope.message, envelope.requestId);
                case RETRYABLE -> {
                    if (attempt >= MAX_ATTEMPTS) {
                        throw FuyaoException.retryExhausted(
                                envelope.code, envelope.message, envelope.requestId, attempt);
                    }
                    backoff(attempt);
                }
            }
        }
    }

    private Envelope execute(WebClient.RequestHeadersSpec<?> spec) {
        String body;
        try {
            body = spec.retrieve().bodyToMono(String.class).block();
        } catch (WebClientResponseException e) {
            // fuyao 正常错误走 200 信封；HTTP 4xx 属永久性配置/凭证问题，不重试
            if (e.getStatusCode().is4xxClientError()) {
                return Envelope.callerError(e.getStatusCode().value(), String.valueOf(e.getStatusCode().value()), null);
            }
            // 5xx/网关类基础设施故障：可重试
            return Envelope.retryable(-1, String.valueOf(e.getStatusCode().value()), null);
        } catch (RuntimeException e) {
            return Envelope.retryable(-1, String.valueOf(e.getMessage()), null);
        }
        try {
            JsonNode root = objectMapper.readTree(body == null ? "" : body);
            int code = root.path("code").asInt(-1);
            if (code == 0) {
                return Envelope.ok(root.path("data"));
            }
            if (code == 3002 || code == 4040) {
                // 3002 行情未就绪 / 4040 dump 数据尚未就绪：同一未就绪语义
                return Envelope.notReady();
            }
            if (code == 4001 || code >= 5000) {
                return Envelope.retryable(code, root.path("message").asText(""), requestId(root));
            }
            // 1xxx / 2xxx / 3001 / 3004 及未知码：调用方错误，零重试
            return Envelope.callerError(code, root.path("message").asText(""), requestId(root));
        } catch (JsonProcessingException e) {
            return Envelope.retryable(-1, "malformed response: " + e.getMessage(), null);
        }
    }

    private void backoff(int attempt) {
        try {
            sleeper.sleep(BASE_BACKOFF.multipliedBy(1L << (attempt - 1)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("fuyao backoff interrupted", e);
        }
    }

    private static String requestId(JsonNode root) {
        JsonNode id = root.path("request_id");
        return id.isTextual() ? id.asText() : null;
    }

    private record Envelope(Kind kind, int code, String message, String requestId, JsonNode data) {

        static Envelope ok(JsonNode data) {
            return new Envelope(Kind.OK, 0, null, null, data);
        }

        static Envelope notReady() {
            return new Envelope(Kind.NOT_READY, 3002, null, null, null);
        }

        static Envelope retryable(int code, String message, String requestId) {
            return new Envelope(Kind.RETRYABLE, code, message, requestId, null);
        }

        static Envelope callerError(int code, String message, String requestId) {
            return new Envelope(Kind.CALLER_ERROR, code, message, requestId, null);
        }

        enum Kind { OK, NOT_READY, RETRYABLE, CALLER_ERROR }
    }
}
