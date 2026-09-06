package com.cosine.stock.app.data.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.setting.executor.UserSecretCmdExe;
import com.cosine.stock.client.dto.DataSourceCmd;
import com.cosine.stock.client.dto.DataSourceVO;
import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.Sleeper;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowTiers;
import com.cosine.stock.infrastructure.security.SecretCrypto;
import com.cosine.stock.infrastructure.storage.datasource.SysDataSourcePoolStore;
import com.cosine.stock.infrastructure.storage.datasource.UserDataSourceEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Clock;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票18 S2（infra 缝）：probe 端点按档位探测 —— WireMock 假上游按档位返回不同能力集。
 * starter key → 批量快照 + tiers.yaml starter 能力集（quote.batch/kline.daily.batch/adj_factor）；
 * none 档（无 key）→ 仅历史日K批量（free-api 通道，能力受限不含 quote）；
 * 403 → capabilities {valid:false,error}；fuyao → snapshotAllMarket limit=1&offset=1 最小探测。
 */
class DataSourceProbeWireMockTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String MASTER_KEY = "ZGV2LW9ubHktLW1hc3Rlci1rZXkhITMyYnl0ZXMhISE=";

    static final WireMockServer TICKFLOW = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
    static final WireMockServer FUYAO = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    DataSourceTestStores.DataSources sources;
    DataSourceTestStores.AuditLogs auditLogs;
    SecretCrypto crypto;
    UserSecretCmdExe secrets;
    DataSourceCredentialCmdExe starterExe;
    DataSourceCredentialCmdExe noneExe;
    DataSourceCredentialCmdExe fuyaoExe;

    @BeforeAll
    static void startMocks() {
        TICKFLOW.start();
        FUYAO.start();

        // tickflow：starter 付费档探测（POST /v1/quotes，header 精确匹配区分好坏 key）
        TICKFLOW.stubFor(post(urlPathEqualTo("/v1/quotes"))
                .withHeader("x-api-key", equalTo("starter-key"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":[{\"symbol\":\"600519.SH\",\"last_price\":10.0}]}")));
        TICKFLOW.stubFor(post(urlPathEqualTo("/v1/quotes"))
                .withHeader("x-api-key", equalTo("bad-key"))
                .willReturn(aResponse().withStatus(403)
                        .withBody("{\"code\":40300,\"message\":\"invalid api key\"}")));
        // tickflow：none 档（无 key）走历史日K批量（free-api 通道）
        TICKFLOW.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":{\"600519.SH\":{\"timestamp\":[1720000000000],"
                                + "\"open\":[10.0],\"high\":[10.1],\"low\":[9.9],\"close\":[10.0],"
                                + "\"volume\":[100.0],\"amount\":[1000.0]}}}")));

        // fuyao：全市场快照最小探测（limit=1&offset=1），header 区分好坏 key
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/prices/snapshot"))
                .withQueryParam("limit", equalTo("1"))
                .withQueryParam("offset", equalTo("1"))
                .withHeader("X-api-key", equalTo("fy-key"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"message\":\"ok\",\"request_id\":\"r1\","
                                + "\"data\":{\"item\":[{\"thscode\":\"600519.SH\"}]}}")));
        FUYAO.stubFor(get(urlPathEqualTo("/api/a-share/prices/snapshot"))
                .withQueryParam("limit", equalTo("1"))
                .withQueryParam("offset", equalTo("1"))
                .withHeader("X-api-key", equalTo("fy-bad"))
                .willReturn(aResponse().withStatus(401).withBody("unauthorized")));
    }

    @AfterAll
    static void stopMocks() {
        TICKFLOW.stop();
        FUYAO.stop();
    }

    @BeforeEach
    void setUp() {
        sources = new DataSourceTestStores.DataSources();
        auditLogs = new DataSourceTestStores.AuditLogs();
        crypto = new SecretCrypto(MASTER_KEY);
        secrets = new UserSecretCmdExe(new DataSourceTestStores.Secrets(), crypto, auditLogs);
        RateLimitTierTable tiers = TickFlowTiers.loadDefault();
        starterExe = exe(new TickFlowClient(webClient(TICKFLOW), tiers, "starter", Clock.systemUTC()), tiers);
        noneExe = exe(new TickFlowClient(webClient(TICKFLOW), tiers, "none", Clock.systemUTC()), tiers);
        fuyaoExe = starterExe;   // fuyao 探测只走 FuyaoClient，tickflow 档位无关
    }

    private static WebClient webClient(WireMockServer mock) {
        return WebClient.builder().baseUrl(mock.baseUrl()).build();
    }

    private DataSourceCredentialCmdExe exe(TickFlowClient tickFlowClient, RateLimitTierTable tiers) {
        // fuyao 探测路径 4xx 即返回不重试（Sleeper no-op：退避等待在单测中零耗时）
        return new DataSourceCredentialCmdExe(sources, secrets, secrets,
                new SysDataSourcePoolStore(null), crypto, tickFlowClient,
                new FuyaoClient(webClient(FUYAO), duration -> { }), tiers, auditLogs);
    }

    private long create(long userId, DataSourceCredentialCmdExe exe, String name,
                        String provider, String tier, String apiKey) {
        DataSourceVO vo = exe.create(userId, new DataSourceCmd(name, provider, tier, apiKey, true));
        return vo.id();
    }

    @Test
    void starterKeyProbeReturnsStarterCapabilitySetFromTiersYaml() {
        long id = create(1L, starterExe, "tf-starter", "tickflow", "starter", "starter-key");

        DataSourceCredentialCmdExe.ProbeResult result = starterExe.probe(1L, id);

        assertThat(result.valid()).isTrue();
        assertThat(result.error()).isNull();
        JsonNode caps = capsOf(result);
        assertThat(caps.path("provider").asText()).isEqualTo("tickflow");
        assertThat(caps.path("tier").asText()).isEqualTo("starter");
        // tiers.yaml starter 档：quote.batch / quote.by_symbol / kline.daily.batch / adj_factor 均登记
        assertThat(caps.path("capabilities").toString())
                .contains("quote.batch", "quote.by_symbol", "kline.daily.batch", "adj_factor");
        // capabilities JSONB 已回写（唯一合法写入口）
        UserDataSourceEntity stored = sources.findById(id).orElseThrow();
        assertThat(stored.getCapabilities()).contains("\"valid\":true").contains("adj_factor");
        // probe 审计（DATA_SOURCE_PROBE）
        assertThat(auditLogs.byAction("DATA_SOURCE_PROBE")).hasSize(1);
    }

    @Test
    void noneTierProbeFallsBackToDailyKlineAndYieldsLimitedCapabilities() {
        // none 档 = 无 key（free-api 通道）
        long id = create(1L, noneExe, "tf-free", "tickflow", "none", null);

        DataSourceCredentialCmdExe.ProbeResult result = noneExe.probe(1L, id);

        assertThat(result.valid()).isTrue();
        JsonNode caps = capsOf(result);
        assertThat(caps.path("tier").asText()).isEqualTo("none");
        // none 档能力受限：仅历史日K，无 quote/adj_factor
        assertThat(caps.path("capabilities").toString())
                .contains("kline.daily.batch", "kline.daily.by_symbol")
                .doesNotContain("quote.batch", "adj_factor");
        TICKFLOW.verify(getRequestedFor(urlPathEqualTo("/v1/klines/batch")));
    }

    @Test
    void rejectedKeyProbeWritesValidFalseWithError() {
        long id = create(1L, starterExe, "tf-bad", "tickflow", "starter", "bad-key");

        DataSourceCredentialCmdExe.ProbeResult result = starterExe.probe(1L, id);

        assertThat(result.valid()).isFalse();
        assertThat(result.error()).isNotBlank();
        assertThat(result.error()).doesNotContain("bad-key");   // 上游回显不含 key
        assertThat(capsOf(result).path("valid").asBoolean()).isFalse();
        UserDataSourceEntity stored = sources.findById(id).orElseThrow();
        assertThat(stored.getCapabilities()).contains("\"valid\":false");
    }

    @Test
    void fuyaoProbeUsesTinyAllMarketSnapshotWindow() {
        long id = create(2L, fuyaoExe, "fy-main", "fuyao", "standard", "fy-key");

        DataSourceCredentialCmdExe.ProbeResult result = fuyaoExe.probe(2L, id);

        assertThat(result.valid()).isTrue();
        JsonNode caps = capsOf(result);
        assertThat(caps.path("provider").asText()).isEqualTo("fuyao");
        assertThat(caps.path("tier").asText()).isEqualTo("standard");
        assertThat(caps.path("capabilities").toString()).contains("snapshot.all_market");
        FUYAO.verify(getRequestedFor(urlPathEqualTo("/api/a-share/prices/snapshot"))
                .withQueryParam("limit", equalTo("1"))
                .withQueryParam("offset", equalTo("1")));
    }

    @Test
    void fuyaoUnauthorizedProbeWritesValidFalse() {
        long id = create(2L, fuyaoExe, "fy-bad", "fuyao", "standard", "fy-bad");

        DataSourceCredentialCmdExe.ProbeResult result = fuyaoExe.probe(2L, id);

        assertThat(result.valid()).isFalse();
        assertThat(capsOf(result).path("error").asText()).isNotBlank();
    }

    @Test
    void probeRejectsForeignSource() {
        long carlSourceId = create(2L, starterExe, "carl-src", "tickflow", "starter", "starter-key");

        assertThatThrownBy(() -> starterExe.probe(1L, carlSourceId))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("数据源配置不存在");
    }

    private static JsonNode capsOf(DataSourceCredentialCmdExe.ProbeResult result) {
        try {
            return JSON.readTree(result.capabilities());
        } catch (Exception e) {
            throw new IllegalStateException("capabilities 不是合法 JSON", e);
        }
    }
}
