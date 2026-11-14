package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.adjustment.AdjustmentEvent;
import com.cosine.stock.domain.market.adjustment.AdjustmentSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票14 S2：fuyao corporate-actions/adjustment-factors 契约（endpoints-prices.md §3）：
 * 请求（单 thscode + X-api-key + from/to 可选）、响应 item[] 归一
 * （ex_date_ms 北京零点 → 日期；dividend/bonus/allotment 字段透传，null 不补零）。
 */
class FuyaoAdjustmentWireMockTest {

    WireMockServer upstream;

    @BeforeEach
    void start() {
        upstream = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        upstream.start();
    }

    @AfterEach
    void stop() {
        upstream.stop();
    }

    FuyaoClient client() {
        return new FuyaoClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(), d -> {
        });
    }

    @Test
    void requestShapeAndItemNormalization() {
        long exMs = LocalDate.of(2026, 6, 10)
                .atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/corporate-actions/adjustment-factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"message":"ok","request_id":"r1","data":{
                                  "thscode":"600519.SH","ticker":"600519","item":[
                                    {"ticker":"600519","ex_date_ms":%d,
                                     "dividend_per_share":0.05,"per_share_bonus":0.3,
                                     "allotment_ratio":0.2,"allotment_price":5.0},
                                    {"ticker":"600519","ex_date_ms":%d,
                                     "dividend_per_share":0.1,"per_share_bonus":0.0}]}}
                                """.formatted(exMs, exMs + 86_400_000L))));

        Optional<JsonNode> data =
                client().adjustmentFactors("fy-key", "600519.SH", null, null);
        assertThat(data).isPresent();
        List<AdjustmentEvent> events = new FuyaoAdjustmentNormalizer().normalize(data.get());

        upstream.verify(getRequestedFor(
                        urlPathEqualTo("/api/a-share/corporate-actions/adjustment-factors"))
                .withHeader("X-api-key", equalTo("fy-key"))
                .withQueryParam("thscode", equalTo("600519.SH")));
        assertThat(events).containsExactly(
                new AdjustmentEvent("600519.SH", LocalDate.of(2026, 6, 10), AdjustmentSource.FUYAO,
                        0.05, 0.3, 0.2, 5.0, null),
                new AdjustmentEvent("600519.SH", LocalDate.of(2026, 6, 11), AdjustmentSource.FUYAO,
                        0.1, 0.0, null, null, null));
    }

    @Test
    void fromToParamsForwardedWhenGiven() {
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/corporate-actions/adjustment-factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":{\"thscode\":\"000001.SZ\",\"item\":[]}}")));
        client().adjustmentFactors("fy-key", "000001.SZ", "2021-01-01", "2026-01-01");
        upstream.verify(getRequestedFor(
                        urlPathEqualTo("/api/a-share/corporate-actions/adjustment-factors"))
                .withQueryParam("from", equalTo("2021-01-01"))
                .withQueryParam("to", equalTo("2026-01-01")));
    }
}
