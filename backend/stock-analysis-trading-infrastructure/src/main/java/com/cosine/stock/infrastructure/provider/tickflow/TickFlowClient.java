package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.RateLimitRule;
import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.domain.market.SlidingWindowRateLimiter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

/**
 * TickFlow 日K客户端（票10 tracer bullet）。
 * 端点形状对齐 tickflow Python SDK（resources/klines.py）：
 * GET {base}/v1/klines/batch?symbols=a,b&period=1d&count=N&adjust=none，
 * 鉴权头 x-api-key；响应 {code:0, data:{symbol:{timestamp:[ms], open:[],...}}}。
 * 限速：tiers.yaml 档位 rpm×batch；超限 fail-fast 抛 TickFlowException(rateLimited)。
 */
public class TickFlowClient {

    public static final String CAP_KLINE_DAILY_BATCH = "kline.daily.batch";
    public static final String CAP_KLINE_MINUTE_BATCH = "kline.minute.batch";
    public static final String CAP_QUOTE_BATCH = "quote.batch";
    /** 复权因子能力（tiers.yaml starter+ 档 adj_factor，票14）。 */
    public static final String CAP_ADJ_FACTOR = "adj_factor";

    private final WebClient webClient;
    private final RateLimitTierTable tierTable;
    private final String tier;
    private final Clock clock;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Object rateLock = new Object();
    private final Map<String, SlidingWindowRateLimiter> limiters = new HashMap<>();

    public TickFlowClient(WebClient webClient, RateLimitTierTable tierTable, String tier, Clock clock) {
        this.webClient = webClient;
        this.tierTable = tierTable;
        this.tier = tier;
        this.clock = clock;
    }

    /**
     * 档位能力预检（用户反馈 2026-09-13：none/free 档点自选股分钟K 500）——
     * UI 触达面在调 batch 前先探档位是否登记该能力，缺失即诚实降级空面，
     * 不进 require 的 fail-closed 抛错（同步管道面仍用 require 大声失败）。
     */
    public boolean hasCapability(String capability) {
        return tierTable.tryResolve(tier, capability).isPresent();
    }

    /**
     * 批量拉日K（不复权原始 OHLCV）。
     * 返回原始响应的 data 节点：{symbol: {timestamp[], open[], high[], low[], close[], volume[], amount[]}}。
     *
     * @param apiKey 可空（none 档无 key）
     * @param count  拉取根数
     */
    public JsonNode dailyBatch(String apiKey, List<String> symbols, int count, Long startMs, Long endMs) {
        return klineBatch(CAP_KLINE_DAILY_BATCH, "1d", apiKey, symbols, count, startMs, endMs);
    }

    /**
     * 批量分钟K（票12）：同 /v1/klines/batch 端点，period=1m（SDK klines.batch 语义）。
     * 限速能力 kline.minute.batch 仅 pro/expert 档登记（分钟K为 TickFlow 独有付费能力）。
     */
    public JsonNode minuteBatch(String apiKey, List<String> symbols, int count, Long startMs, Long endMs) {
        return klineBatch(CAP_KLINE_MINUTE_BATCH, "1m", apiKey, symbols, count, startMs, endMs);
    }

    /**
     * 批量实时快照（票12）：POST /v1/quotes 体 {symbols:[...]}（SDK quotes.get_by_symbols）。
     * 返回原始 data 数组节点：[{symbol, last_price, prev_close, open, high, low, volume, amount, ...}]。
     * 档位缺 quote.batch（none/free）时按限速缺失 fail-closed 抛错——实时行情为付费能力。
     */
    public JsonNode quotesBatch(String apiKey, List<String> symbols) {
        if (symbols.isEmpty()) {
            return objectMapper.createArrayNode();
        }
        RateLimitRule rule = tierTable.require(tier, CAP_QUOTE_BATCH);
        List<List<String>> chunks = chunk(symbols, rule.batch());

        ArrayNode merged = objectMapper.createArrayNode();
        for (List<String> chunk : chunks) {
            acquireSlot(rule, CAP_QUOTE_BATCH);
            JsonNode page = postQuotes(apiKey, chunk);
            if (page.isArray()) {
                page.forEach(merged::add);
            }
        }
        return merged;
    }

    /**
     * 交易所标的目录（checkpoint §三十三；SDK exchanges.get_instruments 语义）：
     * GET /v1/exchanges/{exchange}/instruments?type={type} → data 节点
     * （[{code, exchange, name?, region, symbol, type?}, ...]）。免费通道：
     * 无能力门槛、无限速登记（上游 sync_index_instruments 同不设闸）。
     */
    public JsonNode instrumentsByExchange(String apiKey, String exchange, String type) {
        WebClient.RequestHeadersSpec<?> spec = webClient.get()
                .uri(uri -> {
                    uri.path("/v1/exchanges/" + exchange + "/instruments");
                    if (type != null && !type.isBlank()) {
                        uri.queryParam("type", type);
                    }
                    return uri.build();
                })
                .header("Accept", "application/json");
        return executeForData(spec, apiKey);
    }

    /**
     * 批量复权因子（票14）：GET /v1/klines/ex_factors（SDK klines.ex_factors 语义）。
     * 返回原始 data 节点：{symbol: [{timestamp|trade_date, adj_factor|ex_factor}, ...]}，
     * adj_factor 为单事件比值（非累积）。限速能力 adj_factor 仅 starter+ 档登记
     * （none/free 无复权因子——fail-closed 抛错）。
     */
    public JsonNode adjFactorsBatch(String apiKey, List<String> symbols, Long startMs, Long endMs) {
        if (symbols.isEmpty()) {
            return objectMapper.createObjectNode();
        }
        RateLimitRule rule = tierTable.require(tier, CAP_ADJ_FACTOR);
        List<List<String>> chunks = chunk(symbols, rule.batch());

        ObjectNode merged = objectMapper.createObjectNode();
        for (List<String> chunk : chunks) {
            acquireSlot(rule, CAP_ADJ_FACTOR);
            WebClient.RequestHeadersSpec<?> spec = webClient.get()
                    .uri(uri -> {
                        uri.path("/v1/klines/ex_factors")
                                .queryParam("symbols", String.join(",", chunk));
                        if (startMs != null) {
                            uri.queryParam("start_time", startMs);
                        }
                        if (endMs != null) {
                            uri.queryParam("end_time", endMs);
                        }
                        return uri.build();
                    })
                    .header("Accept", "application/json");
            JsonNode data = executeForData(spec, apiKey);
            data.fields().forEachRemaining(e -> merged.set(e.getKey(), e.getValue()));
        }
        return merged;
    }

    private JsonNode klineBatch(String capability, String period, String apiKey,
                                List<String> symbols, int count, Long startMs, Long endMs) {
        if (symbols.isEmpty()) {
            return objectMapper.createObjectNode();
        }
        RateLimitRule rule = tierTable.require(tier, capability);
        List<List<String>> chunks = chunk(symbols, rule.batch());

        ObjectNode merged = objectMapper.createObjectNode();
        for (List<String> chunk : chunks) {
            acquireSlot(rule, capability);
            JsonNode data = fetchChunk(period, apiKey, chunk, count, startMs, endMs);
            data.fields().forEachRemaining(e -> merged.set(e.getKey(), e.getValue()));
        }
        return merged;
    }

    private void acquireSlot(RateLimitRule rule, String capability) {
        Instant now = clock.instant();
        synchronized (rateLock) {
            SlidingWindowRateLimiter limiter = limiters.computeIfAbsent(capability, c -> new SlidingWindowRateLimiter(rule));
            if (!limiter.tryAcquire(now)) {
                throw TickFlowException.rateLimited(
                        limiter.nextAvailableAt(now).orElse(now), tier, capability);
            }
        }
    }

    private JsonNode fetchChunk(String period, String apiKey, List<String> symbols, int count, Long startMs, Long endMs) {
        WebClient.RequestHeadersSpec<?> spec = webClient.get()
                .uri(uri -> {
                    uri.path("/v1/klines/batch")
                            .queryParam("symbols", String.join(",", symbols))
                            .queryParam("period", period)
                            .queryParam("count", count)
                            .queryParam("adjust", "none");
                    if (startMs != null) {
                        uri.queryParam("start_time", startMs);
                    }
                    if (endMs != null) {
                        uri.queryParam("end_time", endMs);
                    }
                    return uri.build();
                })
                .header("Accept", "application/json");
        return executeForData(spec, apiKey);
    }

    private JsonNode postQuotes(String apiKey, List<String> symbols) {
        ObjectNode requestBody = objectMapper.createObjectNode();
        ArrayNode arr = requestBody.putArray("symbols");
        symbols.forEach(arr::add);
        WebClient.RequestHeadersSpec<?> spec = webClient.post()
                .uri(uri -> uri.path("/v1/quotes").build())
                .header("Accept", "application/json")
                .bodyValue(requestBody.toString());
        return executeForData(spec, apiKey);
    }

    private JsonNode executeForData(WebClient.RequestHeadersSpec<?> spec, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            spec = spec.header("x-api-key", apiKey);
        }
        String body;
        try {
            body = spec.retrieve().bodyToMono(String.class).block();
        } catch (WebClientResponseException e) {
            throw TickFlowException.upstream(e.getStatusCode().value(), e.getResponseBodyAsString());
        } catch (RuntimeException e) {
            throw TickFlowException.upstream(-1, String.valueOf(e.getMessage()));
        }
        try {
            JsonNode root = objectMapper.readTree(body == null ? "" : body);
            JsonNode code = root.path("code");
            if (code.isNumber() && code.asInt() != 0) {
                throw TickFlowException.upstream(code.asInt(), root.path("message").asText(""));
            }
            return root.path("data");
        } catch (TickFlowException e) {
            throw e;
        } catch (Exception e) {
            throw TickFlowException.upstream(-1, "malformed response: " + e.getMessage());
        }
    }

    private static List<List<String>> chunk(List<String> symbols, int size) {
        List<List<String>> chunks = new ArrayList<>();
        for (int i = 0; i < symbols.size(); i += size) {
            chunks.add(symbols.subList(i, Math.min(i + size, symbols.size())));
        }
        return chunks;
    }
}
