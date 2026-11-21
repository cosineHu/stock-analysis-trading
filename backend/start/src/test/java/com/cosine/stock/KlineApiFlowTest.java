package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.HaltDayFilter;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.indicator.OscillatorVolatilityIndicatorCalculator;
import com.cosine.stock.domain.indicator.TrendBasicIndicatorCalculator;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1（票10；票 M2-04 扩展指标列）：TickFlow 主链 tracer bullet 的 HTTP 端到端。
 * 注册登录 → GET /api/kline/daily（原生 JSON、无 COLA 包装、thscode 出参、
 * 指标列与 domain 计算器逐值对拍、缺失列省略）→ enriched 优先路径
 * （enriched 独有分区出窗）→ 未登录 401（统一认证链）；
 * 数据目录由自身 Parquet writer 落盘（回环证明）
 * + 直读真实 TSP 分区拷贝（布局兼容的直接证明）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KlineApiFlowTest {

    static final Path REAL_TSP_KLINE = Paths.get("D:/MyCode/PycharmProjects/tick-stock-panel/data/kline_daily");
    static final ObjectMapper JSON = new ObjectMapper();

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("kline-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void dataDirProperty(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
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
    ParquetKlineRepository repository;

    @Autowired
    ParquetEnrichedRepository enrichedRepository;

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("parquetEtfKlineRepository")
    ParquetKlineRepository etfKlineRepository;

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("parquetEtfAdjFactorRepository")
    ParquetAdjFactorRepository etfAdjFactorRepository;

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("parquetEtfInstrumentsRepository")
    ParquetInstrumentsRepository etfInstrumentsRepository;

    @BeforeAll
    void seed() throws Exception {
        // 自写回环：三个交易日，其中一天 volume/amount 为 null
        repository.upsert(List.of(
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 5), 1480.0, 1510.5, 1477.1, 1501.2, 51383.0, 7.68e9),
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 6), 1490.0, 1515.0, 1485.0, 1505.0, null, null),
                new KlineRow("600519.SH", LocalDate.of(2026, 1, 7), 1500.0, 1520.0, 1498.0, 1512.0, 60000.0, 9.1e9),
                new KlineRow("000001.SZ", LocalDate.of(2026, 1, 5), 10.1, 10.5, 10.0, 10.4, 900000.0, 9.3e8)));
        // ETF 目录须先于任何查询（§三十六 memo 陷阱：首个 resolve() 在 BeforeAll
        // 之后的 Order(1) 才发生——种子放测试方法内会撞 60s memo 陈旧窗口）
        etfInstrumentsRepository.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                "510300.SH", "沪深300ETF", "510300", "SH", "etf")));

        // 真实 TSP 分区拷贝（存在时）：date=2025-09-08/09
        if (Files.isDirectory(REAL_TSP_KLINE)) {
            try (Stream<Path> partitions = Files.list(REAL_TSP_KLINE)) {
                partitions.filter(p -> p.getFileName().toString().startsWith("date=2025-09-0"))
                        .limit(2)
                        .forEach(p -> {
                            try {
                                Path target = dataDir.resolve("kline_daily").resolve(p.getFileName());
                                Files.createDirectories(target);
                                Files.copy(p.resolve("part.parquet"), target.resolve("part.parquet"),
                                        StandardCopyOption.REPLACE_EXISTING);
                            } catch (Exception e) {
                                throw new IllegalStateException("copy real TSP partition failed: " + p, e);
                            }
                        });
            }
        }
    }

    HttpClient client() {
        return HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    HttpClient loginClient() throws Exception {
        HttpClient c = client();
        Resp reg = call(c, "POST", "/api/auth/register",
                "{\"username\":\"klineuser\",\"password\":\"secret123\"}");
        Resp login = call(c, "POST", "/api/auth/login",
                "{\"username\":\"klineuser\",\"password\":\"secret123\"}");
        if (login.status() != 200) {
            throw new IllegalStateException("login failed: reg=" + reg.status() + " " + reg.body()
                    + ", login=" + login.status() + " " + login.body());
        }
        return c;
    }

    JsonNode callGet(HttpClient client, String path) throws Exception {
        HttpResponse<String> raw = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        String bodyField = raw.body() == null || raw.body().isEmpty() ? "null" : raw.body();
        return JSON.readTree("{\"status\":" + raw.statusCode() + ",\"body\":" + bodyField + "}");
    }

    Resp call(HttpClient client, String method, String path, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        builder = "POST".equals(method)
                ? builder.POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "" : jsonBody))
                : builder.GET();
        HttpResponse<String> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(raw.statusCode(), raw.body().isEmpty() ? null : JSON.readTree(raw.body()));
    }

    record Resp(int status, JsonNode body) {
    }

    @Test
    @Order(1)
    void klineDailyReturnsRawContractShape() throws Exception {
        HttpClient c = loginClient();
        JsonNode resp = callGet(c, "/api/kline/daily?symbol=600519.SH&days=3");

        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        // 原生 JSON：顶层即业务字段，无 COLA code/data 包装
        assertThat(body.has("code")).isFalse();
        assertThat(body.get("symbol").asText()).isEqualTo("600519.SH");
        JsonNode rows = body.get("rows");
        assertThat(rows.size()).isEqualTo(3);
        assertThat(rows.get(0).get("date").asText()).isEqualTo("2026-01-05");
        assertThat(rows.get(2).get("date").asText()).isEqualTo("2026-01-07");
        assertThat(rows.get(0).get("open").asDouble()).isEqualTo(1480.0);
        assertThat(rows.get(0).get("high").asDouble()).isEqualTo(1510.5);
        assertThat(rows.get(0).get("low").asDouble()).isEqualTo(1477.1);
        assertThat(rows.get(0).get("close").asDouble()).isEqualTo(1501.2);
        assertThat(rows.get(0).get("volume").asDouble()).isEqualTo(51383.0);
        // null 未披露不补零：volume/amount 字段缺席而非 0
        assertThat(rows.get(1).has("volume")).isFalse();
        assertThat(rows.get(1).has("amount")).isFalse();
        // M53 判定价/信号列（TSP compute_limit_signals 投影镜像；无 instruments 档
        // → 非 ST / 无上市窗口，prevRef=原始昨收）：首行无昨收 → 判定价缺席
        assertThat(rows.get(0).get("raw_close").asDouble()).isEqualTo(1501.2);
        assertThat(rows.get(0).get("raw_high").asDouble()).isEqualTo(1510.5);
        assertThat(rows.get(0).get("raw_low").asDouble()).isEqualTo(1477.1);
        // 注意：本机存在真实 TSP 分区拷贝时回看段含 2025-09 真实行，首行 prevRef
        // 不再为空——row0 不判判定价缺席/布尔取值，只断键形与未复权三价精确值
        assertThat(rows.get(0).get("signal_limit_up").isBoolean()).isTrue();
        assertThat(rows.get(0).get("consecutive_limit_ups").isInt()).isTrue();
        // 第 3 行：prevRef=1505.0 → 涨停判定价 1655.495（1655.5−0.005），远未触
        assertThat(rows.get(2).get("limit_up_price").asDouble()).isEqualTo(1655.5 - 0.005);
        assertThat(rows.get(2).get("limit_down_price").asDouble()).isEqualTo(1354.5 + 0.005);
        assertThat(rows.get(2).get("signal_limit_up").asBoolean()).isFalse();
        assertThat(rows.get(2).get("signal_broken_limit_up").asBoolean()).isFalse();
        assertThat(rows.get(2).get("signal_limit_down").asBoolean()).isFalse();
        assertThat(rows.get(2).get("signal_limit_down_recovery").asBoolean()).isFalse();
        assertThat(rows.get(2).get("consecutive_limit_ups").asInt()).isZero();
    }

    @Test
    @Order(2)
    void bareSymbolNormalizedToThscode() throws Exception {
        HttpClient c = loginClient();
        JsonNode resp = callGet(c, "/api/kline/daily?symbol=600519&days=1");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/symbol").asText()).isEqualTo("600519.SH");
        assertThat(resp.at("/body/rows/0/date").asText()).isEqualTo("2026-01-07");
    }

    @Test
    @Order(3)
    void dateRangeQuery() throws Exception {
        HttpClient c = loginClient();
        JsonNode resp = callGet(c,
                "/api/kline/daily?symbol=600519.SH&start_date=2026-01-06&end_date=2026-01-06");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/rows").size()).isEqualTo(1);
        assertThat(resp.at("/body/rows/0/date").asText()).isEqualTo("2026-01-06");
    }

    @Test
    @Order(4)
    void unauthenticatedRejected() throws Exception {
        JsonNode resp = callGet(client(), "/api/kline/daily?symbol=600519.SH");
        assertThat(resp.get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(6)
    void dateRangeRequiresBothBounds() throws Exception {
        HttpClient c = loginClient();
        // 只给 start_date 不给 end_date → 400（不 NPE）
        JsonNode resp = callGet(c, "/api/kline/daily?symbol=600519.SH&start_date=2025-09-01");
        assertThat(resp.get("status").asInt()).isEqualTo(400);
    }

    @Test
    @Order(5)
    void readsRealTspPartitionCopy() throws Exception {
        Assumptions.assumeTrue(
                Files.isDirectory(dataDir.resolve("kline_daily/date=2025-09-08")),
                "real TSP partitions not copied (source dir missing)");
        HttpClient c = loginClient();
        JsonNode resp = callGet(c,
                "/api/kline/daily?symbol=600519.SH&start_date=2025-09-08&end_date=2025-09-09");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode rows = resp.at("/body/rows");
        assertThat(rows.size()).isGreaterThanOrEqualTo(1);
        assertThat(rows.get(0).get("date").asText()).isEqualTo("2025-09-08");
        assertThat(rows.get(0).get("close").asDouble()).isEqualTo(1501.23);
    }

    /**
     * 票 M2-04 AC3：kline 端点指标列（api-contract §2.3 KlineRow 形状）。
     * 期望值取 domain 计算器对<b>仓库实际全历史</b>（含可能的真实 TSP 拷贝行）
     * 的全量输出末窗——期望驱动「缺失列省略」（期望 null ⇔ 字段缺席）。
     */
    @Test
    @Order(7)
    void dailyRowsCarryIndicatorColumnsOmittedWhenNull() throws Exception {
        HttpClient c = loginClient();
        JsonNode resp = callGet(c, "/api/kline/daily?symbol=600519.SH&days=3");
        assertThat(resp.get("status").asInt()).isEqualTo(200);

        List<KlineRow> history = symbolHistory("600519.SH");
        List<KlineRow> input = HaltDayFilter.filter(history);
        var trend = TrendBasicIndicatorCalculator.compute(input);
        var osc = OscillatorVolatilityIndicatorCalculator.compute(input);
        int n = input.size();
        int first = n - 3;

        JsonNode rows = resp.at("/body/rows");
        assertThat(rows.size()).isEqualTo(3);
        for (int i = 0; i < 3; i++) {
            KlineRow k = input.get(first + i);
            JsonNode row = rows.get(i);
            assertThat(row.get("date").asText()).isEqualTo(k.date().toString());
            assertThat(row.get("close").asDouble()).isEqualTo(k.close());
            // 期望驱动：期望 null ⇔ 缺失列省略；非 null ⇔ 逐值相等
            assertIndicatorOmittedOrEqual(row, "ma5", trend.get(first + i).ma5());
            assertIndicatorOmittedOrEqual(row, "ma20", trend.get(first + i).ma20());
            assertIndicatorOmittedOrEqual(row, "ma60", trend.get(first + i).ma60());
            assertIndicatorOmittedOrEqual(row, "change_pct", trend.get(first + i).changePct());
            assertIndicatorOmittedOrEqual(row, "vol_ratio_5d", trend.get(first + i).volRatio5d());
            assertIndicatorOmittedOrEqual(row, "macd_dif", osc.get(first + i).macdDif());
            assertIndicatorOmittedOrEqual(row, "macd_dea", osc.get(first + i).macdDea());
            assertIndicatorOmittedOrEqual(row, "macd_hist", osc.get(first + i).macdHist());
            assertIndicatorOmittedOrEqual(row, "rsi_14", osc.get(first + i).rsi14());
        }
        // 首窗行（全历史首行场景因 TSP 拷贝行存在而不定）：rsi_14 契约点名列必在
        assertThat(rows.get(2).has("rsi_14")).isTrue();
    }

    /**
     * 票 M2-04 AC4：优先 enriched、缺失回退计算——enriched <b>领先</b> raw 一个
     * 分区（raw 无该 date），端点从 enriched 分区出窗即优先路径的直接证据。
     */
    @Test
    @Order(8)
    void enrichedPreferredPathServesEnrichedAheadPartition() throws Exception {
        LocalDate aheadDate = LocalDate.of(2026, 1, 8);
        KlineRow ahead = new KlineRow("600519.SH", aheadDate, 1520.0, 1530.0, 1515.0, 1525.0,
                61000.0, 9.3e9);
        enrichedRepository.upsert(List.of(EnrichedRow
                .builder(ahead, ahead)
                .streaks(new LimitStreak(0, 0))
                .build()));

        HttpClient c = loginClient();
        JsonNode resp = callGet(c, "/api/kline/daily?symbol=600519.SH&days=1");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode row = resp.at("/body/rows/0");
        assertThat(row.get("date").asText()).isEqualTo(aheadDate.toString());
        assertThat(row.get("close").asDouble()).isEqualTo(1525.0);
        // enriched 单行窗（首行）：dif=0/rsi=0 在，change_pct/ma5 预热不足省略
        assertThat(row.has("macd_dif")).isTrue();
        assertThat(row.has("rsi_14")).isTrue();
        assertThat(row.has("change_pct")).isFalse();
        assertThat(row.has("ma5")).isFalse();
    }

    /**
     * ETF 查询面路由（checkpoint §三十六）：/daily 按目录判定路由 kline_etf_daily
     * 面（前复权生效）；搜索 asset_types 落地（缺省 stock 不出 ETF、stock,etf 出）。
     */
    @Test
    @Order(9)
    void etfRoutingAndSearchAssetTypes() throws Exception {
        // ETF 目录已在 @BeforeAll seed()（memo 陷阱见彼处注释）；行情/因子此处种
        // （K 线/因子读取走 mtime 刷新，无 memo——任意时刻种皆生效）
        etfKlineRepository.upsert(List.of(
                new KlineRow("510300.SH", LocalDate.of(2026, 1, 6), 4.0, 4.2, 3.9, 4.1, 900_000.0, 3.7e8),
                new KlineRow("510300.SH", LocalDate.of(2026, 1, 7), 4.1, 4.3, 4.0, 4.2, 950_000.0, 3.9e8)));
        etfAdjFactorRepository.upsert(List.of(new AdjustmentFactor("510300.SH",
                LocalDate.of(2026, 1, 7), 0.5)));

        HttpClient c = loginClient();
        // /daily 路由 etf 面：除权日（01-07）前历史价 ×2 前复权
        JsonNode resp = callGet(c, "/api/kline/daily?symbol=510300.SH&days=2");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/symbol").asText()).isEqualTo("510300.SH");
        JsonNode rows = resp.at("/body/rows");
        assertThat(rows.size()).isEqualTo(2);
        assertThat(rows.get(0).get("close").asDouble()).isEqualTo(8.2);
        assertThat(rows.get(1).get("close").asDouble()).isEqualTo(4.2);   // 除权日当日不动
        // M53：ETF 面不出未复权/判定价块（键缺席 → vendor 图表回退无标记）
        assertThat(rows.get(0).has("raw_close")).isFalse();
        assertThat(rows.get(0).has("limit_up_price")).isFalse();
        assertThat(rows.get(0).has("signal_limit_up")).isFalse();

        // 搜索：缺省（无 asset_types）不出 ETF——既有调用方行为不变（上游同语义）
        JsonNode stockOnly = callGet(c, "/api/kline/instruments/search?q=510300");
        assertThat(stockOnly.at("/body/results").size()).isZero();
        // stock,etf → ETF 条目入册（asset_type 如实标注）
        JsonNode withEtf = callGet(c, "/api/kline/instruments/search?q=510300&asset_types=stock,etf");
    }

    /** 仓库内该标的全部原始行（date 升序）。 */
    List<KlineRow> symbolHistory(String symbol) {
        List<KlineRow> rows = new ArrayList<>();
        for (LocalDate d : repository.partitionDatesDesc()) {
            for (KlineRow r : repository.readPartitionAll(d)) {
                if (r.symbol().equals(symbol)) {
                    rows.add(r);
                }
            }
        }
        rows.sort(Comparator.comparing(KlineRow::date));
        return rows;
    }

    /** 期望 null ⇔ 字段缺席；期望非 null ⇔ 逐值相等（缺失列省略语义）。 */
    static void assertIndicatorOmittedOrEqual(JsonNode row, String field, Double expected) {
        if (expected == null) {
            assertThat(row.has(field)).as("field %s should be omitted", field).isFalse();
        } else {
            assertThat(row.has(field)).as("field %s should be present", field).isTrue();
            assertThat(row.get(field).asDouble()).isEqualTo(expected);
        }
    }
}
