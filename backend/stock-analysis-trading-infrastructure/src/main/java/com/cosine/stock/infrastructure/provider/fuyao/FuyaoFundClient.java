package com.cosine.stock.infrastructure.provider.fuyao;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.util.UriBuilder;

/**
 * Fuyao 公募基金 REST 客户端（§10.11 基金 MVP，endpoints-fund.md）——
 * <b>独立新类，不并入 {@link FuyaoClient}</b>（工单明示：避免与 FuyaoClient
 * 并行改动面冲突；信封/退避矩阵在此镜像实现，后续如归一再专项票）。
 * 契约对齐 docs/api/endpoints-fund.md：信封 {code, message, request_id, data}，
 * 鉴权头 X-api-key，HTTP 200 不代表业务成功（先查 code）。
 *
 * <p>错误码策略（镜像 {@link FuyaoClient}，README.md 错误矩阵）：
 * <ul>
 *   <li>4001 / 5xxx / 网络错误：指数退避（500ms × 2^n）重试，最多 3 次尝试；</li>
 *   <li>1xxx / 2xxx / <b>3001（未找到基金）/ 3004（该基金类型不支持该能力）</b>：
 *       调用方错误，单次调用直接抛出，零重试；</li>
 *   <li><b>3002（数据尚未准备）</b>：返回 Optional.empty（未就绪语义），
 *       绝不补零、绝不以 null 冒充空结果。</li>
 * </ul>
 *
 * <p>MVP 仅接线三端点（endpoints-fund.md §1/§3/§6）：基金基本资料、净值、
 * 场内行情快照；其余 25 端点（持仓/分红/经理/财务/资讯等）按工单留后续票。
 * fund_type（otc/exchange/reits）与 thscode 共同定位基金（契约公共参数节）；
 * 场内快照端点不接收 fund_type，由服务端按 thscode 识别 ETF/LOF。
 */
public class FuyaoFundClient {

    /** §12.11：4001 指数退避重试 ≤3 次（含首次调用共 4 次尝试）——镜像 FuyaoClient。 */
    static final int MAX_ATTEMPTS = 4;
    static final Duration BASE_BACKOFF = Duration.ofMillis(500);

    /** 基金类型（endpoints-fund.md 公共参数节 fund_type 枚举）。 */
    public enum FundType {
        OTC("otc"), EXCHANGE("exchange"), REITS("reits");

        private final String wire;

        FundType(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    private final WebClient webClient;
    private final Sleeper sleeper;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public FuyaoFundClient(WebClient webClient, Sleeper sleeper) {
        this.webClient = webClient;
        this.sleeper = sleeper;
    }

    /**
     * 基金基本资料（endpoints-fund.md §1）：GET /api/fund/profile/detail，
     * fund_type + 单个 thscode 均必填。data={timestamp, item[]}（单基金——
     * item 首元素即目标行），item[] 携 fund_name/estab_date/company_id/mgmt_name/
     * manager_name/fund_scale/unit_nav/manager_info[]/trade_rule[]/rate_info[]；
     * 可选资料字段可能为 null，null=未披露原样透传（契约避错要点：不得补写
     * 虚构管理人或成立日）。
     */
    public Optional<JsonNode> profileDetail(String apiKey, FundType fundType, String thscode) {
        return get(apiKey, uri -> uri.path("/api/fund/profile/detail")
                .queryParam("fund_type", fundType.wire())
                .queryParam("thscode", thscode));
    }

    /**
     * 基金净值（endpoints-fund.md §3）：GET /api/fund/performance/nav，
     * fund_type + thscode 必填；range 为固定枚举（week/month/tmonth/hyear/year/
     * twoyear/tyear/fyear——<b>不是自然日期区间</b>，禁止传 YYYY-MM-DD；省略=
     * null 只返回最新点）；nav_type=unit/adj/unit,adj（缺省 unit,adj——逗号经
     * queryParam 由 UriBuilder 自动编码）。item[] 字段 nav_date/unit_nav/adj_nav，
     * 未选择的净值类型不出现在响应中；空字段不自动补零。<b>nav_date 实测为毫秒
     * Unix 时间戳</b>（契约未标注类型；2026-09-09 真实留证），CN 日历日归一在
     * app 层（FundQryExe.navDateText），本客户端原样透传。
     */
    public Optional<JsonNode> nav(String apiKey, FundType fundType, String thscode,
                                  String range, String navType) {
        return get(apiKey, uri -> {
            uri.path("/api/fund/performance/nav")
                    .queryParam("fund_type", fundType.wire())
                    .queryParam("thscode", thscode);
            if (range != null && !range.isBlank()) {
                uri.queryParam("range", range);
            }
            if (navType != null && !navType.isBlank()) {
                uri.queryParam("nav_type", navType);
            }
        });
    }

    /**
     * 场内基金行情快照（endpoints-fund.md §6）：GET /api/fund/market/snapshot，
     * 单个 thscode（<b>不接受逗号批量</b>，逗号分隔返回 1002）。支持 ETF/LOF；
     * 场外基金/REITs 无交易所实时行情 → 3004（调用方错误，不重试——契约避错
     * 要点：不要盲目重试）。item[] 携 last_price/open_price/high_price/low_price/
     * prev_price/price_change_ratio_pct/price_change/price_amplitude_ratio_pct/
     * volume/turnover/turnover_ratio_pct。
     */
    public Optional<JsonNode> marketSnapshot(String apiKey, String thscode) {
        return get(apiKey, uri -> uri.path("/api/fund/market/snapshot")
                .queryParam("thscode", thscode));
    }

    /**
     * 基金定期披露重仓股（endpoints-fund.md §2）：GET /api/fund/portfolio/holdings，
     * fund_type + 单个 thscode 均必填。data.item[] 携 stock_name/hold_ratio
     * （百分数原值，8.88=8.88%）/security_market_value_rate_pct/period_increase_rate_pct/
     * investment_rank/publish_date_ms 等；data 另有 total_stock_ratio_pct/main_industry/
     * concentration_ratio 汇总（未披露省略或 null）。<b>定期披露口径非实时组合</b>
     * （契约避错要点，回答须注明披露期）；3002 暂无披露 → Optional.empty。
     */
    public Optional<JsonNode> portfolioHoldings(String apiKey, FundType fundType, String thscode) {
        return get(apiKey, uri -> uri.path("/api/fund/portfolio/holdings")
                .queryParam("fund_type", fundType.wire())
                .queryParam("thscode", thscode));
    }

    // ---------------- 信封/重试矩阵（镜像 FuyaoClient，见类注释归一说明） ----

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
                // 3002 数据尚未准备（基金域同语义）——与 dump 4040 一并归未就绪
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
