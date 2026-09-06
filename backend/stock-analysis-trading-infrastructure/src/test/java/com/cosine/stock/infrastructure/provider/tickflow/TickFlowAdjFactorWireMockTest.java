package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.domain.market.adjustment.AdjustmentEvent;
import com.cosine.stock.domain.market.adjustment.AdjustmentSource;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票14 S2：TickFlow /v1/klines/ex_factors 契约（WireMock 复刻 SDK ex_factors 形状）：
 * 请求（symbols 批参数 + x-api-key）、响应归一（timestamp 毫秒按北京墙钟折算、
 * adj_factor→单事件因子）、限速缺失 fail-closed（none/free 档无复权因子能力）。
 */
class TickFlowAdjFactorWireMockTest {

    /** 2026-06-10 北京零点毫秒（除权事件戳约定）。 */
    static final long EX_MS = LocalDate.of(2026, 6, 10)
            .atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();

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

    TickFlowClient client(RateLimitTierTable tiers) {
        return new TickFlowClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                tiers, "starter", Clock.systemUTC());
    }

    @Test
    void requestShapeAndNormalization() {
        upstream.stubFor(get(urlPathEqualTo("/v1/klines/ex_factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":{
                                  "600519.SH":[{"timestamp":%d,"adj_factor":1.3072}],
                                  "000001.SZ":[{"trade_date":"2025-06-27","ex_factor":0.9512}]}}
                                """.formatted(EX_MS))));
        RateLimitTierTable tiers = TickFlowTiers.single("starter", TickFlowClient.CAP_ADJ_FACTOR, 30, 50);

        var data = client(tiers).adjFactorsBatch("tk-key", List.of("600519.SH", "000001.SZ"), null, null);
        List<AdjustmentEvent> events = new TickFlowAdjFactorNormalizer().normalize(data);

        upstream.verify(getRequestedFor(urlPathEqualTo("/v1/klines/ex_factors"))
                .withHeader("x-api-key", com.github.tomakehurst.wiremock.client.WireMock.equalTo("tk-key"))
                .withQueryParam("symbols",
                        com.github.tomakehurst.wiremock.client.WireMock.equalTo("600519.SH,000001.SZ")));
        assertThat(events).containsExactlyInAnyOrder(
                new AdjustmentEvent("600519.SH", LocalDate.of(2026, 6, 10),
                        AdjustmentSource.TICKFLOW, 0, 0, null, null, 1.3072),
                new AdjustmentEvent("000001.SZ", LocalDate.of(2025, 6, 27),
                        AdjustmentSource.TICKFLOW, 0, 0, null, null, 0.9512));
    }

    @Test
    void startEndTimeParamsForwarded() {
        upstream.stubFor(get(urlPathEqualTo("/v1/klines/ex_factors"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":{}}")));
        RateLimitTierTable tiers = TickFlowTiers.single("starter", TickFlowClient.CAP_ADJ_FACTOR, 30, 50);

        client(tiers).adjFactorsBatch(null, List.of("600519.SH"), 1000L, 2000L);
        upstream.verify(getRequestedFor(urlPathEqualTo("/v1/klines/ex_factors"))
                .withQueryParam("start_time", com.github.tomakehurst.wiremock.client.WireMock.equalTo("1000"))
                .withQueryParam("end_time", com.github.tomakehurst.wiremock.client.WireMock.equalTo("2000")));
    }

    @Test
    void tierWithoutAdjFactorCapabilityFailsClosed() {
        // none 档（无 adj_factor 能力）：fail-closed 抛错，不发请求
        RateLimitTierTable none = TickFlowTiers.single("none", TickFlowClient.CAP_KLINE_DAILY_BATCH, 60, 100);
        TickFlowClient c = new TickFlowClient(
                WebClient.builder().baseUrl(upstream.baseUrl()).build(), none, "none", Clock.systemUTC());
        assertThatThrownBy(() -> c.adjFactorsBatch(null, List.of("600519.SH"), null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("adj_factor");
        upstream.verify(0, getRequestedFor(urlPathEqualTo("/v1/klines/ex_factors")));
    }
}
