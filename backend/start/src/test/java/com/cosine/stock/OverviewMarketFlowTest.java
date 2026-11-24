package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.indicator.MarketIndicators;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import com.cosine.stock.testsupport.Api;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * dashboard-settings-mirror 票02：/api/overview/market 装配镜像。
 * enriched 双分区 + kline 指数条 + MarketIndicators 夹具，断言上游
 * market_overview_builder 语义的 Java 镜像：breadth/change 分布分带、连板 tiers、
 * 代码前缀板块、top 排行、trend aboveMa、radar/emotion、zero-shape（无数据日 200）；
 * 顺带覆盖 /api/settings 未配置分支（本上下文无 AI_* env）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class OverviewMarketFlowTest {

    static final LocalDate D1 = LocalDate.of(2026, 7, 9);
    static final LocalDate D2 = LocalDate.of(2026, 7, 10);

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("ov02-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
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

    @Autowired
    ParquetEnrichedRepository enrichedRepository;

    @Autowired
    ParquetKlineRepository klineRepository;

    @Qualifier("parquetIndexKlineRepository")
    @Autowired
    ParquetKlineRepository indexKlineRepository;

    @Autowired
    ParquetMarketIndicatorsRepository marketIndicatorsRepository;

    @Autowired
    ParquetInstrumentsRepository instrumentsRepository;

    HttpClient client;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        instrumentsRepository.upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow("600001.SH", "演示股份", "600001", "SH", "stock"),
                new ParquetInstrumentsRepository.InstrumentRow("300001.SZ", "演示创科", "300001", "SZ", "stock")));
        seedIndexKlines();
        marketIndicatorsRepository.upsert(D2, new MarketIndicators(
                new MarketIndicators.Breadth(5, 4, 3, 2, 0.8, 0.6, 0.4, 3, 4),
                new MarketIndicators.Concentration(null, null),
                new MarketIndicators.Temperature(null, null, null, null, null),
                null));
        client = Api.loginClient(port, "aov");
    }

    /** 双分区五活跃标的一停牌标的：涨跌幅/连板/板块前缀全覆盖。 */
    void seedEnriched() {
        upsertDay(D1, "600001.SH", 10.0, 0, 4_000_000.0, 1e6, 1.0);
        upsertDay(D1, "000001.SZ", 20.0, 0, 3_000_000.0, 1e6, 1.0);
        upsertDay(D1, "600519.SH", 30.0, 0, 2_000_000.0, 1e6, 1.0);
        upsertDay(D1, "300001.SZ", 5.0, 0, 1_000_000.0, 1e6, 1.0);
        upsertDay(D1, "688001.SH", 50.0, 0, 900_000.0, 1e6, 1.0);
        upsertDay(D1, "000002.SZ", 15.0, 0, 800_000.0, null, 1.0);

        upsertDay(D2, "600001.SH", 11.0, 3, 5_000_000.0, 1e6, 6.0);
        upsertDay(D2, "000001.SZ", 19.0, 0, 1, 4_000_000.0, 1e6, 4.0);
        // M129 真炸板：昨收 30 → 涨停价 33.0；今日最高触及 33.0 而收 30.0
        upsertDayWithHigh(D2, "600519.SH", 30.0, 33.0, 0, 3_000_000.0, 500.0, 1.0);
        upsertDay(D2, "300001.SZ", 5.05, 0, 2_000_000.0, 1e6, 8.0);
        upsertDay(D2, "688001.SH", 50.6, 0, 1_000_000.0, 1e6, 3.0);
        // 真停牌：volume null 且无涨跌幅 → 装配期过滤
        upsertDay(D2, "000002.SZ", 15.0, 0, 800_000.0, null, 1.0);
    }

    void upsertDay(LocalDate date, String symbol, double close, int streakUps,
                   double amount, Double volume, double turnover) {
        upsertDay(date, symbol, close, streakUps, 0, amount, volume, turnover);
    }

    void upsertDay(LocalDate date, String symbol, double close, int streakUps, int streakDowns,
                   double amount, Double volume, double turnover) {
        upsertDayWithHigh(date, symbol, close, close * 1.01, streakUps, streakDowns,
                amount, volume, turnover);
    }

    void upsertDayWithHigh(LocalDate date, String symbol, double close, double high, int streakUps,
                           double amount, Double volume, double turnover) {
        upsertDayWithHigh(date, symbol, close, high, streakUps, 0, amount, volume, turnover);
    }

    void upsertDayWithHigh(LocalDate date, String symbol, double close, double high, int streakUps,
                           int streakDowns, double amount, Double volume, double turnover) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, high,
                close * 0.99, close, volume, amount);
        List<EnrichedRow> rows = new ArrayList<>();
        rows.add(EnrichedRow.builder(raw, raw)
                .streaks(new LimitStreak(streakUps, streakDowns))
                .turnoverRate(turnover)
                .build());
        enrichedRepository.upsert(rows);
    }

    void seedIndexKlines() {
        indexKlineRepository.upsert(List.of(
                new KlineRow("000001.SH", D1, 2990.0, 3005.0, 2985.0, 3000.0, 1e8, 3e10),
                new KlineRow("000001.SH", D2, 3020.0, 3035.0, 3015.0, 3030.0, 1e8, 3.1e10),
                new KlineRow("399001.SZ", D2, 9950.0, 10050.0, 9900.0, 10000.0, 1e8, 2e10)));
    }

    @Test
    void marketOverviewAssemblesRealAggregates() throws Exception {
        var body = Api.call(port, client, "GET", "/api/overview/market").get("body");
        assertThat(body.get("as_of").asText()).isEqualTo("2026-07-10");

        // breadth：000002 真停牌被滤，up=3/down=1/flat=1
        var breadth = body.get("breadth");
        assertThat(breadth.get("total").asInt()).isEqualTo(5);
        assertThat(breadth.get("up").asInt()).isEqualTo(3);
        assertThat(breadth.get("down").asInt()).isEqualTo(1);
        assertThat(breadth.get("flat").asInt()).isEqualTo(1);
        assertThat(breadth.get("up_pct").asDouble()).isEqualTo(60.0, within(1e-9));
        assertThat(breadth.get("down_pct").asDouble()).isEqualTo(20.0, within(1e-9));
        assertThat(breadth.get("strong_up").asInt()).isEqualTo(1);
        assertThat(breadth.get("strong_down").asInt()).isEqualTo(1);

        // amount
        assertThat(body.get("amount").get("total").asDouble()).isEqualTo(15_000_000.0, within(1e-6));
        assertThat(body.get("amount").get("avg").asDouble()).isEqualTo(3_000_000.0, within(1e-6));

        // limit：M129 起炸板真算——600519 昨收 30 触及 33.0 涨停价未封住 → broken=1，
        // 封板率 = 1 涨停 /(1+1) = 50（此前 broken 恒 0 → 恒 100%）
        var limit = body.get("limit");
        assertThat(limit.get("limit_up").asInt()).isEqualTo(1);
        assertThat(limit.get("limit_down").asInt()).isEqualTo(1);
        assertThat(limit.get("broken").asInt()).isEqualTo(1);
        assertThat(limit.get("max_boards").asInt()).isEqualTo(3);
        assertThat(limit.get("seal_rate").asDouble()).isEqualTo(50.0, within(1e-9));
        var tiers = limit.get("tiers");
        assertThat(tiers.size()).isEqualTo(1);
        assertThat(tiers.get(0).get("boards").asInt()).isEqualTo(3);
        assertThat(tiers.get(0).get("count").asInt()).isEqualTo(1);
        assertThat(tiers.get(0).get("stocks").get(0).get("symbol").asText()).isEqualTo("600001.SH");
        assertThat(tiers.get(0).get("stocks").get(0).get("name").asText()).isEqualTo("演示股份");

        // distribution 8 分带（19/20 的浮点误差使 -5% 落 "<-5%" 带；分母=有涨跌幅 5）
        var dist = body.get("distribution");
        assertThat(dist.size()).isEqualTo(8);
        assertThat(dist.get(0).get("label").asText()).isEqualTo("<-5%");
        assertThat(dist.get(0).get("count").asInt()).isEqualTo(1);
        assertThat(dist.get(0).get("pct").asDouble()).isEqualTo(20.0, within(1e-9));
        assertThat(dist.get(1).get("count").asInt()).isEqualTo(0);
        assertThat(dist.get(4).get("count").asInt()).isEqualTo(1);
        assertThat(dist.get(5).get("count").asInt()).isEqualTo(2);
        assertThat(dist.get(5).get("pct").asDouble()).isEqualTo(40.0, within(1e-9));
        assertThat(dist.get(7).get("count").asInt()).isEqualTo(1);

        // boards：代码前缀语义，按 amount 降序
        var boards = body.get("boards");
        assertThat(boards.size()).isEqualTo(4);
        assertThat(boards.get(0).get("board").asText()).isEqualTo("沪主板");
        assertThat(boards.get(0).get("count").asInt()).isEqualTo(2);
        assertThat(boards.get(0).get("up_pct").asDouble()).isEqualTo(50.0, within(1e-9));
        assertThat(boards.get(1).get("board").asText()).isEqualTo("深主板");
        assertThat(boards.get(2).get("board").asText()).isEqualTo("创业板");
        assertThat(boards.get(3).get("board").asText()).isEqualTo("科创板");

        // trend：aboveMa 计数来自 MarketIndicators，pct 以装配 total 为分母；
        // new_high/new_low 来自 60 日收盘极值——夹具只有 2 个分区（<60 行）→ 窗口
        // 不足判 null → 0（M129 起是「窗口不足」而非「无此面」）
        var trend = body.get("trend");
        assertThat(trend.get("above_ma5").asInt()).isEqualTo(4);
        assertThat(trend.get("above_ma5_pct").asDouble()).isEqualTo(80.0, within(1e-9));
        assertThat(trend.get("above_ma20_pct").asDouble()).isEqualTo(60.0, within(1e-9));
        assertThat(trend.get("above_ma60_pct").asDouble()).isEqualTo(40.0, within(1e-9));
        assertThat(trend.get("new_high").asInt()).isEqualTo(0);
        assertThat(trend.get("new_low").asInt()).isEqualTo(0);

        // indices：两日收→涨跌幅（百分比口径），单日条 prev 缺→null
        var indices = body.get("indices");
        assertThat(indices.size()).isEqualTo(4);
        assertThat(indices.get(0).get("symbol").asText()).isEqualTo("000001.SH");
        assertThat(indices.get(0).get("last_price").asDouble()).isEqualTo(3030.0, within(1e-9));
        assertThat(indices.get(0).get("change_pct").asDouble()).isEqualTo(1.0, within(1e-9));
        assertThat(indices.get(1).get("symbol").asText()).isEqualTo("399001.SZ");
        assertThat(indices.get(1).get("change_pct").isNull()).isTrue();

        // top 排行
        assertThat(body.get("top_gainers").get(0).get("symbol").asText()).isEqualTo("600001.SH");
        assertThat(body.get("top_gainers").get(0).get("name").asText()).isEqualTo("演示股份");
        assertThat(body.get("top_gainers").get(0).get("change_pct").asDouble())
                .isEqualTo(0.10, within(1e-9));
        assertThat(body.get("top_gainers").get(0).get("board").asText()).isEqualTo("沪主板");
        assertThat(body.get("top_losers").get(0).get("symbol").asText()).isEqualTo("000001.SZ");
        assertThat(body.get("turnover_leaders").get(0).get("symbol").asText()).isEqualTo("600001.SH");
        assertThat(body.get("active_leaders").get(0).get("symbol").asText()).isEqualTo("300001.SZ");

        // radar 六维 + emotion：主线无 rank 面恒 50；分带标签合法性
        var radar = body.get("radar");
        assertThat(radar.size()).isEqualTo(6);
        assertThat(radar.get(0).get("key").asText()).isEqualTo("index");
        assertThat(radar.get(0).get("value").asInt()).isEqualTo(70); // score(1.0, -2.5, 2.5)
        assertThat(radar.get(5).get("key").asText()).isEqualTo("mainline");
        assertThat(radar.get(5).get("value").asInt()).isEqualTo(50);
        int score = body.get("emotion").get("score").asInt();
        assertThat(score).isBetween(0, 100);
        assertThat(body.get("emotion").get("label").asText()).isIn("强势", "偏暖", "震荡", "偏冷", "冰点");

        // activity：turnover 非空均值 (6+4+1+8+3)/5；量比族需 6 行前置窗口，
        // 夹具 2 个分区不足 → vol_ratio 回落上游默认 1、放量占比 0（M129 起真算路径）
        assertThat(body.get("activity").get("avg_turnover").asDouble()).isEqualTo(4.4, within(1e-9));
        assertThat(body.get("activity").get("high_turnover").asInt()).isEqualTo(2);
        assertThat(body.get("activity").get("vol_ratio").asDouble()).isEqualTo(1.0, within(1e-9));
        assertThat(body.get("activity").get("high_vol_ratio").asDouble()).isEqualTo(0.0, within(1e-9));

        // concept/industry rank 无面 → 空表
        assertThat(body.get("concept_rank").get("leading").isArray()).isTrue();
        assertThat(body.get("concept_rank").get("leading").size()).isEqualTo(0);
        assertThat(body.get("industry_rank").get("lagging").size()).isEqualTo(0);
    }

    @Test
    void asOfResolvesNearestPartitionBackward() throws Exception {
        var body = Api.call(port, client, "GET", "/api/overview/market?as_of=2026-07-09").get("body");
        assertThat(body.get("as_of").asText()).isEqualTo("2026-07-09");
        // 首分区无前日 → 全体涨跌幅 null → up/down 0，flat=装配 total（停牌仍滤）
        assertThat(body.get("breadth").get("total").asInt()).isEqualTo(5);
        assertThat(body.get("breadth").get("up").asInt()).isEqualTo(0);
        assertThat(body.get("breadth").get("flat").asInt()).isEqualTo(5);
        assertThat(body.get("distribution").get(0).get("count").asInt()).isEqualTo(0);
    }

    @Test
    void unknownAsOfReturnsZeroShape200() throws Exception {
        var body = Api.call(port, client, "GET", "/api/overview/market?as_of=2000-01-01").get("body");
        assertThat(body.get("as_of").isNull()).isTrue();
        assertThat(body.get("breadth").get("total").asInt()).isEqualTo(0);
        assertThat(body.get("radar").size()).isEqualTo(0);
        assertThat(body.get("emotion").get("label").asText()).isEqualTo("暂无");
        assertThat(body.get("limit").get("tiers").size()).isEqualTo(0);
    }

    @Test
    void intradayIndicesEndpointServesRowsAndCount() throws Exception {
        var body = Api.call(port, client, "GET", "/api/intraday/indices").get("body");
        assertThat(body.get("count").asInt()).isEqualTo(4);
        var rows = body.get("rows");
        assertThat(rows.size()).isEqualTo(4);
        assertThat(rows.get(0).get("symbol").asText()).isEqualTo("000001.SH");
        assertThat(rows.get(0).get("name").asText()).isEqualTo("上证指数");
        assertThat(rows.get(0).get("last_price").asDouble()).isEqualTo(3030.0, within(1e-9));
        assertThat(rows.get(0).get("change_pct").asDouble()).isEqualTo(1.0, within(1e-9));
        // 非核心符号：instruments 名称面解析，无 kline 条 → 价格 null
        var custom = Api.call(port, client, "GET",
                "/api/intraday/indices?symbols=600001.SH").get("body");
        assertThat(custom.get("rows").get(0).get("name").asText()).isEqualTo("演示股份");
        assertThat(custom.get("rows").get(0).get("last_price").isNull()).isTrue();
    }

    @Test
    void settingsUnconfiguredWithoutAiEnv() throws Exception {
        var body = Api.call(port, client, "GET", "/api/settings").get("body");
        assertThat(body.get("has_ai_key").asBoolean()).isFalse();
        assertThat(body.get("ai_configured").asBoolean()).isFalse();
        assertThat(body.get("ai_api_key_masked").asText()).isEmpty();
        var status = Api.call(port, client, "GET", "/api/strategies/ai/status").get("body");
        assertThat(status.get("configured").asBoolean()).isFalse();
    }
}
