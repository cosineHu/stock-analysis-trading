package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.provider.eastmoney.EastmoneyClient;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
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
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * M29-P3：个股查询族<b>数据面</b>契约——/api/stock-analysis/levels 与
 * /api/stock/detail。空态/参数边界已由 ScatteredCloseoutFlowTest（levels）与
 * StockDetailFlowTest（detail 空库）锚定，但<b>有数据</b>的真算形状零断言：
 * PriceLevels 11 类价位的非空产出、series 带状序列、detail 聚合的 quote/
 * indicators 手算值与六区块诚实降级（eastmoney mock → available=false 不造数）。
 *
 * <p>种子：600100.SH 130 根工作日（→LAST=09-11）enriched + kline 双面同值、
 * instruments 目录真名。close = 10+0.2(i−1) 线性——缺口位不产生（相邻 bar 重叠）
 * 是种子的诚实属性，不 assert gap 非空。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StockQueriesDataFlowTest {

    static final int BARS = 130;
    static final LocalDate LAST = LocalDate.of(2026, 9, 11);
    static final String SYMBOL = "600100.SH";

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("stock-queries-flow-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.ai.report.enabled", () -> "false");
        registry.add("app.data.fuyao.base-url", () -> "http://127.0.0.1:1");
        registry.add("app.data.tickflow.base-url", () -> "http://127.0.0.1:1");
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

    /** 挡东财外呼（测试不出外网）；未打桩默认 null → 四区块降级 available=false。 */
    @MockitoBean
    EastmoneyClient eastmoney;

    @Autowired
    ParquetEnrichedRepository enrichedRepository;

    @Autowired
    ParquetKlineRepository klineRepository;

    @Autowired
    ParquetInstrumentsRepository instrumentsRepository;

    HttpClient alice;

    static double closeAt(int i) {
        return 10.0 + 0.2 * (i - 1);
    }

    @BeforeAll
    void seedAndLogin() throws Exception {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = LAST;
        while (days.size() < BARS) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.minusDays(1);
        }
        java.util.Collections.reverse(days);
        List<KlineRow> klines = new ArrayList<>();
        List<EnrichedRow> enriched = new ArrayList<>();
        for (int i = 1; i <= BARS; i++) {
            double close = closeAt(i);
            KlineRow raw = new KlineRow(SYMBOL, days.get(i - 1), close * 0.995,
                    close * 1.01, close * 0.99, close, 1_000_000.0 + 100.0 * i, 5e8);
            klines.add(raw);
            enriched.add(EnrichedRow.builder(raw, raw)
                    .streaks(new LimitStreak(0, 0))
                    .turnoverRate(5.0)
                    .build());
        }
        klineRepository.upsert(klines);
        enrichedRepository.upsert(enriched);
        instrumentsRepository.upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                SYMBOL, "演示股份", "600100", "SH", "stock")));
        alice = Api.loginClient(port, "m29sq");
    }

    private JsonNode get(String path) throws Exception {
        return Api.call(port, alice, "GET", path);
    }

    /**
     * levels 真算：11 组键俱在；有数据面非空（sr/boll/keltner×3/atr_stop 需要
     * 20/60/120 根预热，130 根种子下全部产出）；close/日期窗/series 形状手锚。
     */
    @Test
    @Order(1)
    void levelsComputeRealShapes() throws Exception {
        JsonNode resp = get("/api/stock-analysis/levels?symbol=" + SYMBOL + "&days=120");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("symbol").asText()).isEqualTo(SYMBOL);
        assertThat(body.get("close").asDouble()).isCloseTo(closeAt(BARS), within(1e-6));
        assertThat(body.get("summary").asText()).isNotEqualTo("无数据");
        assertThat(body.get("dates").size()).isEqualTo(120);
        assertThat(body.get("dates").get(119).asText()).isEqualTo(LAST.toString());

        for (String key : new String[]{"sr", "pivot", "extreme", "boll", "keltner_s",
                "keltner_m", "keltner_l", "atr_stop", "gap", "fib", "round"}) {
            assertThat(body.at("/levels/" + key).isArray())
                    .as("levels.%s 必须在位", key).isTrue();
        }
        // 线性缓涨种子下可确定性产出的组（筹码/布林/Keltner 三带/ATR 通道/枢轴/
        // 前高前低/斐波/整数关口——close 10→35.8 区间含 15/20/25/30/35 整数位）
        for (String key : new String[]{"sr", "pivot", "extreme", "boll", "keltner_s",
                "keltner_m", "keltner_l", "atr_stop", "fib", "round"}) {
            assertThat(body.at("/levels/" + key).size())
                    .as("levels.%s 应有产出", key).isPositive();
        }
        // series：boll/keltner×3/atr 五键，带状数组长度 = 样本 120
        for (String key : new String[]{"boll", "keltner_s", "keltner_m", "keltner_l", "atr"}) {
            assertThat(body.at("/series/" + key).isObject())
                    .as("series.%s 必须在位", key).isTrue();
        }
        assertThat(body.at("/series/boll/upper").size()).isEqualTo(120);
        assertThat(body.at("/series/atr/stop_loss").size()).isEqualTo(120);
    }

    /** levels days=30（下界）最小窗：keltner_l（ma120）无产出是诚实空而非缺键。 */
    @Test
    @Order(2)
    void levelsMinWindowLeavesLongBandEmpty() throws Exception {
        JsonNode resp = get("/api/stock-analysis/levels?symbol=" + SYMBOL + "&days=30");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("dates").size()).isEqualTo(30);
        assertThat(body.get("close").asDouble()).isCloseTo(closeAt(BARS), within(1e-6));
        assertThat(body.at("/levels/keltner_s").size()).isPositive();   // ma20 → 有
        assertThat(body.at("/levels/keltner_l").size()).isZero();       // ma120 → 无（不造）
        assertThat(body.at("/series/keltner_l").isObject()).isTrue();   // 键仍在（空带）
    }

    /**
     * detail 聚合数据面：available=true + 目录真名 + quote 手算（收/前收/涨跌/
     * 换手）+ indicators（ma5 = kline 末 5 收均值）+ 概念热度空表 + 市场位置
     * 诚实 unknown + 六区块降级；匿名 200（公共 GET 矩阵）。
     */
    @Test
    @Order(3)
    void detailAggregatesComputedBlocks() throws Exception {
        JsonNode resp = get("/api/stock/detail?symbol=600100");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("symbol").asText()).isEqualTo(SYMBOL);
        assertThat(body.get("name").asText()).isEqualTo("演示股份");
        assertThat(body.get("available").asBoolean()).isTrue();
        assertThat(body.get("trade_date").asText()).isEqualTo(LAST.toString());

        JsonNode quote = body.get("quote");
        assertThat(quote.get("close").asDouble()).isCloseTo(closeAt(BARS), within(1e-9));
        assertThat(quote.get("prev_close").asDouble()).isCloseTo(closeAt(BARS - 1), within(1e-9));
        assertThat(quote.get("change_pct").asDouble())
                .isCloseTo((closeAt(BARS) / closeAt(BARS - 1) - 1) * 100, within(1e-4));
        assertThat(quote.get("turnover_rate").asDouble()).isCloseTo(5.0, within(1e-9));
        assertThat(quote.get("trade_date").asText()).isEqualTo(LAST.toString());
        for (String key : new String[]{"open", "high", "low", "volume", "amount"}) {
            assertThat(quote.has(key)).as("quote 缺键 %s", key).isTrue();
        }

        JsonNode indicators = body.get("indicators");
        double ma5 = 0;
        for (int i = BARS - 4; i <= BARS; i++) {
            ma5 += closeAt(i);
        }
        assertThat(indicators.get("ma5").asDouble()).isCloseTo(ma5 / 5, within(1e-6));
        assertThat(indicators.get("ma60").asDouble()).isPositive();
        assertThat(indicators.get("limit_up_streak").asInt()).isZero();

        // 概念面：ext store 无配置 → 空表；市场位置诚实 unknown（不臆造龙头）
        assertThat(body.get("concepts").isArray()).isTrue();
        assertThat(body.get("concepts").size()).isZero();
        assertThat(body.at("/market_position/available").asBoolean()).isFalse();
        assertThat(body.at("/market_position/stock_role").asText()).isEqualTo("unknown");

        // 六区块（东财 mock null / fuyao 死端口）：available=false + note 如实
        for (String block : new String[]{"fund_flow", "institution", "news",
                "finance", "valuation", "dividends"}) {
            assertThat(body.at("/" + block + "/available").asBoolean())
                    .as("%s 区块应降级", block).isFalse();
            assertThat(body.at("/" + block + "/note").asText()).isNotBlank();
        }

        // 公共只读面：匿名 200（与 StockDetailFlowTest 空库面互补——此处为有数据面）
        JsonNode anon = Api.call(port, Api.newClient(), "GET",
                "/api/stock/detail?symbol=600100");
        assertThat(anon.get("status").asInt()).isEqualTo(200);
        assertThat(anon.at("/body/available").asBoolean()).isTrue();
    }

    /** detail 未知标的：latest 分区存在但该标的无行 → available=false + 注记。 */
    @Test
    @Order(4)
    void detailUnknownSymbolHonestUnavailable() throws Exception {
        JsonNode resp = get("/api/stock/detail?symbol=999999.SZ");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("available").asBoolean()).isFalse();
        assertThat(body.get("note").asText()).contains("无 enriched 行");
        assertThat(body.at("/fund_flow/available").asBoolean()).isFalse();
    }
}
