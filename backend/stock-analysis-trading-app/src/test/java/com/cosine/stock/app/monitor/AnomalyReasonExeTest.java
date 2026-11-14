package com.cosine.stock.app.monitor;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M3-07：异动原因取数 + 告警注入执行器单测（WireMock 假上游 + 可拨钟）：
 * 注入文案/ext 三键、TTL 正缓存（同标的单次上游调用）、负缓存（3002/网络
 * 失败整个 TTL 至多一次——不重试风暴）、无 SYSTEM 密钥零调用、无标的
 * 事件不注入、畸形响应降级。
 */
class AnomalyReasonExeTest {

    static final Path FIXTURES = Path.of("../stock-analysis-trading-infrastructure/src/test/resources/fuyao");

    WireMockServer upstream;
    List<Duration> sleeps;
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-09-08T01:00:00Z"));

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

    AnomalyReasonExe exe(boolean withKey) {
        FuyaoClient client = new FuyaoClient(
                WebClient.builder().baseUrl(upstream.baseUrl()).build(), sleeps::add);
        SystemDataSourceKeys keys = withKey
                ? provider -> Optional.of("pool-key")
                : provider -> Optional.empty();
        // fuyaoKey 子类覆写规避进程环境变量 FUYAO_API_KEY 不确定性（LadderOfficialExeTest 先例）
        return new AnomalyReasonExe(client, keys, new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.of("UTC");
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        }, 300) {
            @Override
            String fuyaoKey() {
                return withKey ? "pool-key" : null;
            }
        };
    }

    String fixture(String name) throws Exception {
        return Files.readString(FIXTURES.resolve(name));
    }

    void stubOk() throws Exception {
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(fixture("anomaly-analysis-stock-ok.json"))));
    }

    void stubError(String fixture) throws Exception {
        upstream.stubFor(get(urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(fixture(fixture))));
    }

    private static Map<String, Object> event(String symbol, String message) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("symbol", symbol);
        event.put("message", message);
        return event;
    }

    // ---------------- 注入 ----------------

    @Test
    void enrichAppendsReasonAndExtKeys() throws Exception {
        stubOk();
        AnomalyReasonExe exe = exe(true);
        Map<String, Object> event = event("600519.SH", "监控触发 · 现价 1600");
        exe.enrich(event);

        assertThat(event.get("message"))
                .isEqualTo("监控触发 · 现价 1600 · 原因: 主力资金持续流入，白酒板块情绪升温，盘中出现大幅上涨");
        assertThat(event.get("anomaly_reason")).asString().contains("主力资金持续流入");
        assertThat(event.get("anomaly_labels")).isEqualTo("大幅上涨");
        assertThat(event.get("anomaly_keywords")).asList()
                .containsExactly("主力净流入", "板块异动", "大幅上涨");
        // X-api-key 头 = SYSTEM 池密钥（非用户密钥）
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))
                .get(0).getHeader("X-api-key")).isEqualTo("pool-key");
    }

    @Test
    void enrichSkipsBlankSymbolAndMissingReason() {
        AnomalyReasonExe exe = exe(true);
        Map<String, Object> noSymbol = new LinkedHashMap<>();
        noSymbol.put("symbol", "");
        noSymbol.put("message", "市场行");
        exe.enrich(noSymbol);
        assertThat(noSymbol).doesNotContainKey("anomaly_reason");
        assertThat(noSymbol.get("message")).isEqualTo("市场行");

        Map<String, Object> nullSymbol = event(null, "无标的");
        exe.enrich(nullSymbol);
        assertThat(nullSymbol).doesNotContainKey("anomaly_reason");
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))).isEmpty();
    }

    @Test
    void enrichDegradesToNoReasonOnUpstreamMiss() throws Exception {
        stubError("error-3002.json");
        AnomalyReasonExe exe = exe(true);
        Map<String, Object> event = event("600519.SH", "监控触发");
        exe.enrich(event);
        assertThat(event.get("message")).isEqualTo("监控触发");
        assertThat(event).doesNotContainKey("anomaly_reason");
    }

    // ---------------- 缓存语义 ----------------

    @Test
    void positiveCacheHitsWithinTtlAndRefetchesAfter() throws Exception {
        stubOk();
        AnomalyReasonExe exe = exe(true);
        assertThat(exe.reasonOf("600519.SH")).isPresent();
        assertThat(exe.reasonOf("600519.SH")).isPresent();
        // TTL 内同标的：仅一次上游调用
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))).hasSize(1);

        now.set(now.get().plusSeconds(301));   // 拨过 TTL → 重取
        assertThat(exe.reasonOf("600519.SH")).isPresent();
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))).hasSize(2);
    }

    @Test
    void negativeCachePreventsRetryStormOnFailure() throws Exception {
        stubError("error-3002.json");
        AnomalyReasonExe exe = exe(true);
        for (int i = 0; i < 5; i++) {
            exe.enrich(event("600519.SH", "监控触发"));   // 连续 5 次告警
        }
        // 负缓存：整个 TTL 窗至多一次上游调用（不重试风暴）
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))).hasSize(1);

        now.set(now.get().plusSeconds(301));
        exe.enrich(event("600519.SH", "监控触发"));
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))).hasSize(2);
    }

    @Test
    void callerErrorDegradesWithoutThrowing() throws Exception {
        stubError("error-1001.json");
        AnomalyReasonExe exe = exe(true);
        Map<String, Object> event = event("600519.SH", "监控触发");
        exe.enrich(event);   // 不抛（错误码矩阵降级为无原因）
        assertThat(event.get("message")).isEqualTo("监控触发");
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))).hasSize(1);
    }

    @Test
    void noSystemKeyMeansZeroUpstreamCalls() {
        AnomalyReasonExe exe = exe(false);
        Map<String, Object> event = event("600519.SH", "监控触发");
        exe.enrich(event);
        assertThat(event.get("message")).isEqualTo("监控触发");
        assertThat(upstreamRequests()).isZero();
    }

    @Test
    void batchFetchSplitsAtUpstreamLimit() throws Exception {
        stubOk();
        AnomalyReasonExe exe = exe(true);
        List<String> symbols = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            symbols.add("60051%d.SH".formatted(i % 10));
        }
        exe.reasonsOf(symbols);
        // 51 标的 → 50/批切两批（契约上限按去重前 token 计数）
        assertThat(upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock")))).hasSize(2);
    }

    private long upstreamRequests() {
        return upstream.findAll(getRequestedFor(
                urlPathEqualTo("/api/a-share/special-data/anomaly-analysis-stock"))).size();
    }
}
