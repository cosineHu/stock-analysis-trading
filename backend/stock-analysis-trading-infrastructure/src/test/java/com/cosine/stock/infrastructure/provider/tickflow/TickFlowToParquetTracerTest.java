package com.cosine.stock.infrastructure.provider.tickflow;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.reactive.function.client.WebClient;

import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票10 tracer bullet（S2 收口）：WireMock 上游 → TickFlowClient → Normalizer
 * → Parquet 落盘 → 按标的读回。打穿 provider→存储 全缝，不打真实上游。
 */
class TickFlowToParquetTracerTest {

    static final ObjectMapper JSON = new ObjectMapper();

    WireMockServer upstream;

    @TempDir
    Path dataDir;

    @BeforeEach
    void start() {
        upstream = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        upstream.start();
    }

    @AfterEach
    void stop() {
        upstream.stop();
    }

    @Test
    void fetchNormalizePersistReadBack() throws Exception {
        // 两个标的、两个交易日（ts 为北京 2026-01-05/06 15:00 对应 UTC 毫秒）
        upstream.stubFor(get(urlPathEqualTo("/v1/klines/batch")).willReturn(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"code":0,"data":{
                          "600519.SH":{"timestamp":[1767596400000,1767685200000],
                            "open":[1480,1490],"high":[1510,1515],"low":[1477,1485],
                            "close":[1501,1505],"volume":[51383,null],"amount":[7.68e9,null]},
                          "000001":{"timestamp":[1767596400000],
                            "open":[10.1],"high":[10.5],"low":[10.0],"close":[10.4],
                            "volume":[900000.0],"amount":[9.3e8]}}}""")));

        TickFlowClient client = new TickFlowClient(
                WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                TickFlowTiers.loadDefault(), "none", Clock.systemUTC());
        ParquetKlineRepository repo = new ParquetKlineRepository(dataDir.toString());

        JsonNode data = client.dailyBatch(null, List.of("600519.SH", "000001"), 120, null, null);
        List<KlineRow> rows = new TickFlowDailyNormalizer().normalize(data);
        repo.upsert(rows);

        List<KlineRow> moutai = repo.readDaily("600519.SH", 10);
        assertThat(moutai).hasSize(2);
        assertThat(moutai).extracting(KlineRow::date).containsExactly(
                LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 6));
        // 裸代码 000001 已归一为 thscode
        assertThat(repo.readDaily("000001.SZ", 10)).hasSize(1);
        // null 保留
        assertThat(moutai.get(1).volume()).isNull();
    }
}
