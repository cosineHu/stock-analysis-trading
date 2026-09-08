package com.cosine.stock.infrastructure.provider.fuyao;

import com.cosine.stock.domain.market.HotListRow;
import com.cosine.stock.domain.market.HotRankTrendRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S2（票 M4-08）：FuyaoClient 热度数据面三族端点（热股榜/飙升榜/个股排名走势，
 * endpoints-special-data.md §6/§5/§8）对 WireMock 复刻契约——请求形状（X-api-key
 * + period wire 值 / 单 thscode + YYYY-MM-DD 区间）、响应信封、错误码矩阵
 * （3002 未就绪→empty 零重试、4001 退避≤3）+ Normalizer 归一（canonical、畸形行
 * 跳过、null 不补零）。fixture 从 src/test/resources/fuyao/ 读取（契约快照的
 * 可执行形态）。
 */
class FuyaoHotListWireMockTest {

    static final Path FIXTURES = Path.of("src/test/resources/fuyao");

    WireMockServer upstream;
    List<Duration> sleeps;
    final FuyaoHotListNormalizer normalizer = new FuyaoHotListNormalizer();

    @BeforeEach
    void start() {
        upstream = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        upstream.start();
        sleeps = new ArrayList<>();
    }

    @AfterEach
    void stop() {
        upstream.stop();
    }

    FuyaoClient client() {
        return new FuyaoClient(WebClient.builder().baseUrl(upstream.baseUrl()).build(),
                sleeps::add);
    }

    String fixture(String name) throws Exception {
        return Files.readString(FIXTURES.resolve(name));
    }

    void stub(String path, String bodyFile) throws Exception {
        upstream.stubFor(get(urlPathEqualTo(path))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(fixture(bodyFile))));
    }

    // ---------------- 热股榜（§6） ----------------

    @Test
    void hotStockListRequestShapeAndPassthrough() throws Exception {
        stub("/api/a-share/special-data/hot-stock-list", "hot-stock-list-ok.json");
        JsonNode data = client().hotStockList("fk-test-123",
                FuyaoClient.HotListPeriod.DAY).orElseThrow();

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(request.getUrl()).contains("period=day");

        // data = {timestamp, item[]} 原样透传（客户端返回原始 data 节点）
        assertThat(data.path("timestamp").asLong()).isEqualTo(1757236800000L);
        assertThat(data.path("item")).hasSize(4);
        // null 保留不补零：heat=null 行原样为 null
        assertThat(data.path("item").get(1).path("heat").isNull()).isTrue();

        // Normalizer 归一：canonical + 畸形行跳过 + null 不补零
        List<HotListRow> rows = normalizer.normalizeList(data);
        assertThat(rows).hasSize(3);   // not-a-code 畸形行跳过，不中止整批
        assertThat(rows.get(0).thscode()).isEqualTo("600519.SH");
        assertThat(rows.get(1).thscode()).isEqualTo("000001.SZ");   // 后缀归一大写
        assertThat(rows.get(1).heat()).isNull();                    // null = 未披露
        assertThat(rows.get(1).rankChange()).isEqualTo(-1);
        assertThat(rows.get(2).rank()).isEqualTo(3);
    }

    @Test
    void hotStockListNotReady3002ReturnsEmptyNoRetry() throws Exception {
        stub("/api/a-share/special-data/hot-stock-list", "error-3002.json");
        assertThat(client().hotStockList("k", FuyaoClient.HotListPeriod.DAY)).isEmpty();
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))))
                .hasSize(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void hotStockListRateLimited4001RetriesWithBackoff() throws Exception {
        stub("/api/a-share/special-data/hot-stock-list", "error-4001.json");
        assertThatThrownBy(() -> client().hotStockList("k", FuyaoClient.HotListPeriod.DAY))
                .isInstanceOf(FuyaoException.class)
                .satisfies(e -> assertThat(((FuyaoException) e).upstreamCode()).isEqualTo(4001));
        assertThat(upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-list"))))
                .hasSize(4);
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000),
                Duration.ofMillis(2000));
    }

    // ---------------- 飙升榜（§5） ----------------

    @Test
    void skyrocketListRequestShapeAndNullFieldsPreserved() throws Exception {
        stub("/api/a-share/special-data/skyrocket-list", "skyrocket-list-ok.json");
        JsonNode data = client().skyrocketList("fk-test-123",
                FuyaoClient.HotListPeriod.DAY).orElseThrow();

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/skyrocket-list"))).get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        assertThat(request.getUrl()).contains("period=day");

        List<HotListRow> rows = normalizer.normalizeList(data);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).thscode()).isEqualTo("002104.SZ");
        assertThat(rows.get(0).rankChange()).isEqualTo(15);
        // rank_change/rank_trend null = 未披露，原样保留
        assertThat(rows.get(1).rankChange()).isNull();
        assertThat(rows.get(1).rankTrend()).isNull();
    }

    @Test
    void skyrocketListNotReady3002ReturnsEmpty() throws Exception {
        stub("/api/a-share/special-data/skyrocket-list", "error-3002.json");
        assertThat(client().skyrocketList("k", FuyaoClient.HotListPeriod.HOUR)).isEmpty();
        assertThat(sleeps).isEmpty();
    }

    // ---------------- 个股排名走势（§8） ----------------

    @Test
    void rankTrendRequestShapeSingleCodeAndDateStrings() throws Exception {
        stub("/api/a-share/special-data/hot-stock-rank-trend", "hot-stock-rank-trend-ok.json");
        JsonNode data = client().hotStockRankTrend("fk-test-123", "600519.SH",
                "2025-01-01", "2025-06-30").orElseThrow();

        var request = upstream.findAll(
                getRequestedFor(urlPathEqualTo("/api/a-share/special-data/hot-stock-rank-trend")))
                .get(0);
        assertThat(request.getHeader("X-api-key")).isEqualTo("fk-test-123");
        // 单 thscode + YYYY-MM-DD 字符串形态（非毫秒戳——契约避错要点）
        assertThat(request.getUrl()).contains("thscode=600519.SH")
                .contains("start_date=2025-01-01").contains("end_date=2025-06-30");

        // 归一：无排名日期（rank=null）保留为 null 行；畸形 date 行跳过不中止
        List<HotRankTrendRow> rows = normalizer.normalizeTrend(data);
        assertThat(rows).hasSize(3);
        assertThat(rows.get(0).date().toString()).isEqualTo("2025-01-02");
        assertThat(rows.get(0).rank()).isEqualTo(5);
        assertThat(rows.get(1).rank()).isEqualTo(3);
        assertThat(rows.get(2).rank()).isNull();   // 当日未上榜/未披露——不补零不补行
    }

    @Test
    void rankTrendNotReady3002ReturnsEmpty() throws Exception {
        stub("/api/a-share/special-data/hot-stock-rank-trend", "error-3002.json");
        assertThat(client().hotStockRankTrend("k", "600519.SH",
                "2025-01-01", "2025-06-30")).isEmpty();
        assertThat(sleeps).isEmpty();
    }
}
