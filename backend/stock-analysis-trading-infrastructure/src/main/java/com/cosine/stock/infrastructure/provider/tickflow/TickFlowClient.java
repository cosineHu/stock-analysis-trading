package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.RateLimitRule;
import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.domain.market.SlidingWindowRateLimiter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * TickFlow 日K客户端（票10 tracer bullet）。
 * 端点形状对齐 tickflow Python SDK（resources/klines.py）：
 * GET {base}/v1/klines/batch?symbols=a,b&period=1d&count=N&adjust=none，
 * 鉴权头 x-api-key；响应 {code:0, data:{symbol:{timestamp:[ms], open:[],...}}}。
 * 限速：tiers.yaml 档位 rpm×batch；超限 fail-fast 抛 TickFlowException(rateLimited)。
 */
public class TickFlowClient {

    public static final String CAP_KLINE_DAILY_BATCH = "kline.daily.batch";

    private final WebClient webClient;
    private final RateLimitTierTable tierTable;
    private final String tier;
    private final Clock clock;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Object rateLock = new Object();
    private SlidingWindowRateLimiter limiter;

    public TickFlowClient(WebClient webClient, RateLimitTierTable tierTable, String tier, Clock clock) {
        this.webClient = webClient;
        this.tierTable = tierTable;
        this.tier = tier;
        this.clock = clock;
    }

    /**
     * 批量拉日K（不复权原始 OHLCV）。
     * 返回原始响应的 data 节点：{symbol: {timestamp[], open[], high[], low[], close[], volume[], amount[]}}。
     *
     * @param apiKey 可空（none 档无 key）
     * @param count  拉取根数
     */
    public JsonNode dailyBatch(String apiKey, List<String> symbols, int count, Long startMs, Long endMs) {
        if (symbols.isEmpty()) {
            return objectMapper.createObjectNode();
        }
        RateLimitRule rule = tierTable.require(tier, CAP_KLINE_DAILY_BATCH);
        List<List<String>> chunks = chunk(symbols, rule.batch());

        ObjectNode merged = objectMapper.createObjectNode();
        for (List<String> chunk : chunks) {
            acquireSlot(rule);
            JsonNode data = fetchChunk(apiKey, chunk, count, startMs, endMs);
            data.fields().forEachRemaining(e -> merged.set(e.getKey(), e.getValue()));
        }
        return merged;
    }

    private void acquireSlot(RateLimitRule rule) {
        Instant now = clock.instant();
        synchronized (rateLock) {
            if (limiter == null) {
                limiter = new SlidingWindowRateLimiter(rule);
            }
            if (!limiter.tryAcquire(now)) {
                throw TickFlowException.rateLimited(
                        limiter.nextAvailableAt(now).orElse(now), tier, CAP_KLINE_DAILY_BATCH);
            }
        }
    }

    private JsonNode fetchChunk(String apiKey, List<String> symbols, int count, Long startMs, Long endMs) {
        WebClient.RequestHeadersSpec<?> spec = webClient.get()
                .uri(uri -> {
                    uri.path("/v1/klines/batch")
                            .queryParam("symbols", String.join(",", symbols))
                            .queryParam("period", "1d")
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
        if (apiKey != null && !apiKey.isBlank()) {
            spec = spec.header("x-api-key", apiKey);
        }
        String body;
        try {
            body = spec.retrieve().bodyToMono(String.class).block();
        } catch (org.springframework.web.reactive.function.client.WebClientResponseException e) {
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
