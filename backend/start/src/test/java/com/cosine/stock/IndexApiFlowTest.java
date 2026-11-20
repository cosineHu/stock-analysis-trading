package com.cosine.stock;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * M29-P1：指数行情四端点 HTTP 契约（checkpoint §三十三面）——此前仅
 * ParitySweep 扫过 sync_instruments 挂载，daily/minute/sync_daily 三端点与
 * daily 的双模式/指标预热截取零覆盖（补记一百零二清单修正：abnormal 误报
 * 已覆盖后，index 是剩余最大缺口族）。
 *
 * <p>种子：000001.SH 140 根交易日 bar（2026-03 附近 → LAST=09-11，收 3000+5i
 * 线性）+ instruments_index 目录一行（index_info/name 消费面）。sync 双端点
 * 走 tickflow WireMock 全栈：目录两所回包 → klines.batch 紧凑数组（北京墙钟
 * ts→日期）→ 落 kline_index_daily → GET daily 回读闭环（round-trip）。
 *
 * <p>口径锚点：days 模式回看 = 2+120 分区（窗口前仅 2 根预热）——首行 ma5/ma60
 * 键缺是诚实预热截取（NaN≡null 键不输出）；range 模式回看 = start−120 自然日
 * （≈84 交易日）→ 窗口首行 ma60 在位。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IndexApiFlowTest {

    static final int BARS = 140;
    static final LocalDate LAST = LocalDate.of(2026, 9, 11);
    static final String INDEX = "000001.SH";

    /** sync 回读闭环用新分区（LAST 之后两个交易日，不与种子重叠）。 */
    static final LocalDate SYNC_D1 = LocalDate.of(2026, 9, 14);
    static final LocalDate SYNC_D2 = LocalDate.of(2026, 9, 15);

    static final WireMockServer tickflow = new WireMockServer(
            WireMockConfiguration.wireMockConfig().dynamicPort());

    static {
        tickflow.start();
    }

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("index-api-flow-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopMock() {
        tickflow.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.data.tickflow.base-url", tickflow::baseUrl);
        registry.add("app.data.fuyao.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.ai.report.enabled", () -> "false");
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @LocalServerPort
    int port;

    @Autowired
    @Qualifier("parquetIndexKlineRepository")
    ParquetKlineRepository indexKlineRepository;

    @Autowired
    @Qualifier("parquetIndexInstrumentsRepository")
    ParquetInstrumentsRepository indexInstrumentsRepository;

    HttpClient alice;

    /** 截至最后一日的 count 个工作日（升序）。 */
    static List<LocalDate> businessDays(int count) {
        List<LocalDate> out = new ArrayList<>(count);
        LocalDate day = LAST;
        while (out.size() < count) {
            if (day.getDayOfWeek().getValue() <= 5) {
                out.add(day);
            }
            day = day.minusDays(1);
        }
        java.util.Collections.reverse(out);
        return out;
    }

    static double closeAt(int i) {
        return 3000.0 + 5.0 * (i - 1);
    }

    static long beijingMillis(LocalDate d) {
        return d.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
    }

    @BeforeAll
    void seedAndLogin() throws Exception {
        List<KlineRow> rows = new ArrayList<>();
        List<LocalDate> days = businessDays(BARS);
        for (int i = 1; i <= days.size(); i++) {
            double close = closeAt(i);
            rows.add(new KlineRow(INDEX, days.get(i - 1), close - 3, close + 4,
                    close - 5, close, 1.0e8, 3.0e10));
        }
        indexKlineRepository.upsert(rows);
        indexInstrumentsRepository.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                INDEX, "上证指数", "000001", "SH", "index")));
        alice = Api.loginClient(port, "m29idx");
    }

    private JsonNode fetch(String path) throws Exception {
        return Api.call(port, alice, "GET", path);
    }

    /** days 模式：窗口形状 + 预热截取诚实边界 + 匿名公共面 200。 */
    @Test
    @Order(1)
    void dailyDaysModeShapeWarmupAndPublicAccess() throws Exception {
        JsonNode resp = fetch("/api/index/daily?symbol=" + INDEX + "&days=120");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("symbol").asText()).isEqualTo(INDEX);
        assertThat(body.get("name").asText()).isEqualTo("上证指数");
        assertThat(body.get("source").asText()).isEqualTo("parquet:kline_index_daily");
        for (String key : new String[]{"symbol", "name", "code", "exchange", "asset_type"}) {
            assertThat(body.at("/index_info").has(key)).as("index_info 缺键 %s", key).isTrue();
        }
        assertThat(body.at("/index_info/asset_type").asText()).isEqualTo("index");

        JsonNode rows = body.get("rows");
        assertThat(rows.size()).isEqualTo(120);
        // 日期升序，末行 = LAST
        assertThat(rows.get(0).get("date").asText())
                .isLessThan(rows.get(1).get("date").asText());
        assertThat(rows.get(119).get("date").asText()).isEqualTo(LAST.toString());
        for (String key : new String[]{"symbol", "date", "open", "high", "low", "close",
                "volume", "amount"}) {
            assertThat(rows.get(119).has(key)).as("末行缺基础键 %s", key).isTrue();
        }

        // 预热截取（回看 = 窗口前仅 2 分区）：首行 ma5/ma60 键缺——NaN≡null 不输出
        assertThat(rows.get(0).has("ma5")).isFalse();
        assertThat(rows.get(0).has("ma60")).isFalse();
        // 末行全指标在位（ma5 = 末 5 收均值手算；rsi/boll/kdj/atr 键在）
        JsonNode last = rows.get(119);
        double ma5 = 0;
        for (int i = BARS - 4; i <= BARS; i++) {
            ma5 += closeAt(i);
        }
        assertThat(last.get("ma5").asDouble()).isCloseTo(ma5 / 5, within(1e-6));
        assertThat(last.get("change_pct").asDouble())
                .isCloseTo(closeAt(BARS) / closeAt(BARS - 1) - 1, within(1e-9));
        for (String key : new String[]{"ma10", "ma20", "ma30", "ma60", "vol_ma5",
                "rsi_6", "rsi_14", "boll_upper", "boll_lower", "kdj_k", "atr_14"}) {
            assertThat(last.has(key)).as("末行缺指标键 %s", key).isTrue();
        }

        // 公共只读面（用户体系 v2 矩阵）：匿名 200
        JsonNode anon = Api.call(port, Api.newClient(), "GET",
                "/api/index/daily?symbol=" + INDEX + "&days=5");
        assertThat(anon.get("status").asInt()).isEqualTo(200);
        assertThat(anon.at("/body/rows").size()).isEqualTo(5);
    }

    /** 区间模式 + 参数校验（days 越界/symbol 形状/start 缺 end/坏格式 → 400）。 */
    @Test
    @Order(2)
    void dailyRangeModeAndParamValidation() throws Exception {
        List<LocalDate> days = businessDays(BARS);
        LocalDate start = days.get(130);
        JsonNode resp = fetch("/api/index/daily?symbol=" + INDEX
                + "&start_date=" + start + "&end_date=" + LAST);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode rows = resp.get("body").get("rows");
        assertThat(rows.size()).isEqualTo(10);
        assertThat(rows.get(0).get("date").asText()).isEqualTo(start.toString());
        // 区间回看 = start−120 自然日（≈84 交易日）→ 窗口首行 ma60 已在位
        assertThat(rows.get(0).has("ma60")).isTrue();

        assertThat(fetch("/api/index/daily?symbol=" + INDEX + "&days=0")
                .get("status").asInt()).isEqualTo(400);
        assertThat(fetch("/api/index/daily?symbol=" + INDEX + "&days=1827")
                .get("status").asInt()).isEqualTo(400);
        assertThat(fetch("/api/index/daily?symbol=AAPL&days=5")
                .get("status").asInt()).isEqualTo(400);
        assertThat(fetch("/api/index/daily?days=5").get("status").asInt()).isEqualTo(400);
        // start 给了 end 缺（parseDate null）与坏格式均 400
        assertThat(fetch("/api/index/daily?symbol=" + INDEX + "&start_date=" + start)
                .get("status").asInt()).isEqualTo(400);
        assertThat(fetch("/api/index/daily?symbol=" + INDEX
                + "&start_date=2026/09/01&end_date=" + LAST).get("status").asInt()).isEqualTo(400);
    }

    /** 分钟线：未接线诚实空面（200 + rows=[] + source=unavailable + date 透传）；匿名 401。 */
    @Test
    @Order(3)
    void minuteHonestEmptyAndAuth() throws Exception {
        JsonNode resp = fetch("/api/index/minute?symbol=" + INDEX + "&date=" + LAST);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/symbol").asText()).isEqualTo(INDEX);
        assertThat(resp.at("/body/name").asText()).isEqualTo("上证指数");
        assertThat(resp.at("/body/date").asText()).isEqualTo(LAST.toString());
        assertThat(resp.at("/body/rows").size()).isZero();
        assertThat(resp.at("/body/source").asText()).isEqualTo("unavailable");

        JsonNode anon = Api.call(port, Api.newClient(), "GET",
                "/api/index/minute?symbol=" + INDEX);
        assertThat(anon.get("status").asInt()).isEqualTo(401);
    }

    /** sync_daily days 边界（30..5000 之外 → 400，校验先于外呼）。 */
    @Test
    @Order(4)
    void syncDailyValidatesDays() throws Exception {
        assertThat(Api.call(port, alice, "POST", "/api/index/sync_daily?days=29")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, alice, "POST", "/api/index/sync_daily?days=5001")
                .get("status").asInt()).isEqualTo(400);
    }

    /**
     * 同步双端点全栈闭环：WireMock 目录（SH/SZ 两所、BJ 空数组）→
     * sync_instruments count=2 → klines.batch 紧凑数组 → sync_daily 落 4 行 →
     * GET daily days=2 回读到 stub 收盘价（同步面与查询面同仓互证）。
     */
    @Test
    @Order(5)
    void syncInstrumentsAndDailyRoundTrip() throws Exception {
        tickflow.resetAll();
        tickflow.stubFor(get(urlPathEqualTo("/v1/exchanges/SH/instruments"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":[{"symbol":"000001.SH","name":"上证指数",
                                  "code":"000001","exchange":"SH","type":"index"}]}
                                """)));
        tickflow.stubFor(get(urlPathEqualTo("/v1/exchanges/SZ/instruments"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":[{"symbol":"399001.SZ","name":"深证成指",
                                  "code":"399001","exchange":"SZ","type":"index"}]}
                                """)));
        tickflow.stubFor(get(urlPathEqualTo("/v1/exchanges/BJ/instruments"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":[]}")));
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":{
                                  "000001.SH":{
                                    "timestamp":[%d,%d],
                                    "open":[3100.0,3110.0],"high":[3140.0,3150.0],
                                    "low":[3090.0,3100.0],"close":[3130.0,3140.0],
                                    "volume":[1.2e8,1.3e8],"amount":[3.5e10,3.6e10]},
                                  "399001.SZ":{
                                    "timestamp":[%d,%d],
                                    "open":[10300.0,10320.0],"high":[10400.0,10420.0],
                                    "low":[10250.0,10270.0],"close":[10380.0,10400.0],
                                    "volume":[1.5e8,1.6e8],"amount":[2.5e10,2.6e10]}}}
                                """.formatted(
                                beijingMillis(SYNC_D1), beijingMillis(SYNC_D2),
                                beijingMillis(SYNC_D1), beijingMillis(SYNC_D2)))));

        JsonNode instruments = Api.call(port, alice, "POST", "/api/index/sync_instruments");
        assertThat(instruments.get("status").asInt()).isEqualTo(200);
        assertThat(instruments.at("/body/ok").asBoolean()).isTrue();
        assertThat(instruments.at("/body/count").asInt()).isEqualTo(2);

        JsonNode sync = Api.call(port, alice, "POST", "/api/index/sync_daily?days=60");
        assertThat(sync.get("status").asInt()).isEqualTo(200);
        assertThat(sync.at("/body/status").asText()).isEqualTo("ok");
        assertThat(sync.at("/body/index_count").asInt()).isEqualTo(2);
        assertThat(sync.at("/body/rows_written").asInt()).isEqualTo(4);

        // 回读闭环：最近两分区 = SYNC_D1/D2，收盘 = stub 值
        JsonNode daily = fetch("/api/index/daily?symbol=" + INDEX + "&days=2");
        assertThat(daily.at("/body/rows").size()).isEqualTo(2);
        assertThat(daily.at("/body/rows/0/date").asText()).isEqualTo(SYNC_D1.toString());
        assertThat(daily.at("/body/rows/0/close").asDouble()).isEqualTo(3130.0);
        assertThat(daily.at("/body/rows/1/date").asText()).isEqualTo(SYNC_D2.toString());
        assertThat(daily.at("/body/rows/1/close").asDouble()).isEqualTo(3140.0);

        // 同步端点非公共面：匿名 401
        JsonNode anon = Api.call(port, Api.newClient(), "POST", "/api/index/sync_daily?days=60");
        assertThat(anon.get("status").asInt()).isEqualTo(401);
    }

    /**
     * [M30 修] 单所失败保留存量目录：SH 所 500 → SZ fresh 覆盖、SH 存量（种子
     * 000001.SH）保留——修复前全量覆写会把 SH 抹除，syncDaily 从此不再拉 SH
     * （2026-09-07 起 SH 族 222 只断档 55 个交易日的实证根因）。
     */
    @Test
    @Order(6)
    void syncInstrumentsRetainsCatalogOnExchangeFailure() throws Exception {
        tickflow.resetAll();
        tickflow.stubFor(get(urlPathEqualTo("/v1/exchanges/SH/instruments"))
                .willReturn(aResponse().withStatus(500).withBody("upstream boom")));
        tickflow.stubFor(get(urlPathEqualTo("/v1/exchanges/SZ/instruments"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":[{"symbol":"399001.SZ","name":"深证成指",
                                  "code":"399001","exchange":"SZ","type":"index"}]}
                                """)));
        tickflow.stubFor(get(urlPathEqualTo("/v1/exchanges/BJ/instruments"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":0,\"data\":[]}")));
        tickflow.stubFor(get(urlPathEqualTo("/v1/klines/batch"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"code":0,"data":{
                                  "000001.SH":{
                                    "timestamp":[%d],
                                    "open":[3100.0],"high":[3140.0],"low":[3090.0],
                                    "close":[3130.0],"volume":[1.2e8],"amount":[3.5e10]},
                                  "399001.SZ":{
                                    "timestamp":[%d],
                                    "open":[10300.0],"high":[10400.0],"low":[10250.0],
                                    "close":[10380.0],"volume":[1.5e8],"amount":[2.5e10]}}}
                                """.formatted(beijingMillis(SYNC_D1), beijingMillis(SYNC_D1)))));

        JsonNode instruments = Api.call(port, alice, "POST", "/api/index/sync_instruments");
        assertThat(instruments.get("status").asInt()).isEqualTo(200);
        // 入库数 = SZ fresh 1 + SH 存量 1（失败所不蒸发）
        assertThat(instruments.at("/body/count").asInt()).isEqualTo(2);
        assertThat(indexInstrumentsRepository.all()).containsKey(INDEX);
        assertThat(indexInstrumentsRepository.all()).containsKey("399001.SZ");

        // syncDaily 目录仍含 SH → SH 日K 继续被拉（days=2：SYNC_D1 本轮重写 3130；
        // SYNC_D2 = Order(5) 留存的最新分区 3140）
        JsonNode sync = Api.call(port, alice, "POST", "/api/index/sync_daily?days=60");
        assertThat(sync.get("status").asInt()).isEqualTo(200);
        assertThat(sync.at("/body/index_count").asInt()).isEqualTo(2);
        assertThat(sync.at("/body/rows_written").asInt()).isEqualTo(2);
        JsonNode daily = fetch("/api/index/daily?symbol=" + INDEX + "&days=2");
        assertThat(daily.at("/body/rows/0/date").asText()).isEqualTo(SYNC_D1.toString());
        assertThat(daily.at("/body/rows/0/close").asDouble()).isEqualTo(3130.0);
        assertThat(daily.at("/body/rows/1/date").asText()).isEqualTo(SYNC_D2.toString());
        assertThat(daily.at("/body/rows/1/close").asDouble()).isEqualTo(3140.0);
    }
}
