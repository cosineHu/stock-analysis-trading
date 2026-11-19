package com.cosine.stock;

import com.cosine.stock.app.ai.AnalysisReport;
import com.cosine.stock.app.decision.DecisionSignalExe;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.indicator.MarketIndicators;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.net.http.HttpClient;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

/**
 * S1（候选票 03）：决策信号闭环 HTTP 面——抽取校验（非法 action 整卡丢弃、
 * 越界 score/非法置信度/非正价位归 null 不夹幅造值）、前向归因（1/3/5 交易日
 * hit 判定；watch 恒 null；视野未到保持 partial）、Beta 先验权重（±20% 夹幅、
 * watch 零样本 = 1.0）。enriched 直写种子 hermetic。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DecisionSignalFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("decision-signal-s1-data");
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

    @Autowired
    ParquetEnrichedRepository enrichedRepository;

    @Autowired
    ParquetMarketIndicatorsRepository marketIndicatorsRepository;

    @Autowired
    DecisionSignalExe signalExe;

    static final LocalDate D1 = LocalDate.of(2026, 7, 1);
    static final String BUY_SYM = "600001.SH";
    static final String WATCH_SYM = "000001.SZ";

    HttpClient alice;

    @BeforeAll
    void seed() throws Exception {
        seedEnriched();
        // 温度计：D1=30（<45 保守，触发大盘护栏④）；D1+1=60（非保守）
        marketIndicatorsRepository.upsert(D1, new MarketIndicators(
                new MarketIndicators.Breadth(5, 2, 1, 1, 0.4, 0.2, 0.2, 2, 4),
                new MarketIndicators.Concentration(null, null),
                new MarketIndicators.Temperature(30.0, 30.0, 30.0, 30.0, 30.0), 1000.0));
        marketIndicatorsRepository.upsert(D1.plusDays(1), new MarketIndicators(
                new MarketIndicators.Breadth(5, 4, 3, 2, 0.8, 0.6, 0.4, 3, 4),
                new MarketIndicators.Concentration(null, null),
                new MarketIndicators.Temperature(60.0, 60.0, 60.0, 60.0, 60.0), 1010.0));
        alice = Api.loginClient(port, "dsig");
    }

    /** 6 交易日 × 2 标的单调上行种子（buy 信号 1/3/5 日视野全命中）。 */
    void seedEnriched() {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            LocalDate date = D1.plusDays(i - 1);
            rows.add(row(BUY_SYM, date, 10.0 + i));
            rows.add(row(WATCH_SYM, date, 8.0 + i * 0.5));
        }
        enrichedRepository.upsert(rows);
    }

    private static EnrichedRow row(String symbol, LocalDate date, double close) {
        KlineRow raw = new KlineRow(symbol, date, close - 0.1, close + 0.1, close - 0.2,
                close, 1_000_000.0, 5e8);
        return EnrichedRow.builder(raw, raw).streaks(new LimitStreak(0, 0)).build();
    }

    @Test
    @Order(1)
    void emptyShapes() throws Exception {
        JsonNode list = Api.call(port, alice, "GET", "/api/decision-signals");
        assertThat(list.get("status").asInt()).isEqualTo(200);
        assertThat(list.at("/body/signals").size()).isZero();
        assertThat(list.at("/body/stats/actions").size()).isZero();

        JsonNode eval = Api.call(port, alice, "POST", "/api/decision-signals/evaluate", "{}");
        assertThat(eval.at("/body/evaluated").asInt()).isZero();
    }

    @Test
    @Order(2)
    void extractionValidationDropsHallucinatedAction() {
        String period = "close";
        // 非法 action 整卡丢弃
        AnalysisReport bad = report(new AnalysisReport.DecisionSignalCard(
                80, "strong_buy", "high", 11.0, 9.5, 13.0, 14.0));
        assertThat(signalExe.extractFromReport("rpt-bad", BUY_SYM, D1, period, bad)).isFalse();
        // 无信号卡跳过
        assertThat(signalExe.extractFromReport("rpt-none", BUY_SYM, D1, period,
                report(null))).isFalse();
        // 合法卡落库：score 越界置 null、非法置信度置 null、非正价位置 null（不夹幅造值）
        AnalysisReport good = report(new AnalysisReport.DecisionSignalCard(
                120, "BUY", "certain", 11.0, -1.0, 13.0, null));
        assertThat(signalExe.extractFromReport("rpt-good", BUY_SYM, D1, period, good)).isTrue();
        // 同报告幂等
        assertThat(signalExe.extractFromReport("rpt-good", BUY_SYM, D1, period, good)).isFalse();

        AnalysisReport watch = report(new AnalysisReport.DecisionSignalCard(
                55, "watch", "medium", null, null, null, null));
        assertThat(signalExe.extractFromReport("rpt-watch", WATCH_SYM, D1, period, watch)).isTrue();
    }

    @Test
    @Order(3)
    void guardrailsScaleClampAndStopBackfill() {
        // 护栏②：buy 85 分（strong_buy 档）→ 无资金流确认夹分 59（watch 档），raw 留痕
        AnalysisReport strong = report(new AnalysisReport.DecisionSignalCard(
                85, "buy", "high", 12.0, null, 15.0, 16.0));
        assertThat(signalExe.extractFromReport("rpt-clamp", WATCH_SYM, D1, "close", strong)).isTrue();
        // 护栏①：score 70 落 buy 档但 action=watch → 矛盾记录（不丢弃）
        AnalysisReport conflict = report(new AnalysisReport.DecisionSignalCard(
                70, "watch", "low", null, 9.0, null, null));
        assertThat(signalExe.extractFromReport("rpt-conflict", BUY_SYM, D1, "close", conflict)).isTrue();
        // 无护栏信号：watch 50（观望档自洽）→ 无 guardrail_reason
        AnalysisReport clean = report(new AnalysisReport.DecisionSignalCard(
                50, "watch", "medium", null, null, null, null));
        assertThat(signalExe.extractFromReport("rpt-clean", WATCH_SYM, D1.plusDays(1), "close", clean)).isTrue();

        JsonNode list;
        try {
            list = Api.call(port, alice, "GET", "/api/decision-signals?limit=50");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        JsonNode clamped = byReportInSignals(list, "rpt-clamp");
        assertThat(clamped.get("raw_score").asInt()).isEqualTo(85);
        // 护栏链叠加取更严：资金流夹 59 → 大盘保守（温度计 30<45）再夹 52
        assertThat(clamped.get("score").asInt()).isEqualTo(52);
        assertThat(clamped.get("scale").asText()).isEqualTo("watch"); // 夹后落观望档
        assertThat(clamped.get("confidence").asText()).isEqualTo("medium"); // high 降级
        assertThat(clamped.get("guardrail_reason").asText()).contains("资金流不可用").contains("大盘环境偏谨慎").contains("52");
        assertThat(clamped.get("stop_backfilled").asBoolean()).isTrue(); // 止损缺失已回填
        assertThat(clamped.get("stop_price").asDouble()).isEqualTo(12.0 * 0.97, offset(0.01)); // 锚=进场价

        JsonNode conflictRow = byReportInSignals(list, "rpt-conflict");
        assertThat(conflictRow.get("score").asInt()).isEqualTo(70);      // watch 不夹分
        assertThat(conflictRow.get("scale").asText()).isEqualTo("buy");
        assertThat(conflictRow.get("guardrail_reason").asText()).contains("矛盾");
        assertThat(conflictRow.get("stop_backfilled").asBoolean()).isFalse(); // 止损已给

        JsonNode cleanRow = byReportInSignals(list, "rpt-clean");
        // 无矛盾/夹分，但止损缺失 → 回填护栏原因如实留痕（矛盾与夹分两项不得出现）
        assertThat(cleanRow.get("guardrail_reason").asText()).contains("回填").doesNotContain("矛盾").doesNotContain("资金流");
        assertThat(cleanRow.get("scale").asText()).isEqualTo("watch");
        assertThat(cleanRow.get("stop_backfilled").asBoolean()).isTrue();
    }

    private static JsonNode byReportInSignals(JsonNode listResp, String reportId) {
        for (JsonNode s : listResp.at("/body/signals")) {
            if (reportId.equals(s.get("report_id").asText())) {
                return s;
            }
        }
        return null;
    }

    @Test
    @Order(4)
    void forwardAttributionAndBetaWeights() throws Exception {
        JsonNode eval = Api.call(port, alice, "POST", "/api/decision-signals/evaluate", "{}");
        assertThat(eval.get("status").asInt()).isEqualTo(200);
        // 6 交易日覆盖 1/3/5 视野，10 日视野未到 → 5 条 pending 全部有进展
        assertThat(eval.at("/body/evaluated").asInt()).isEqualTo(5);

        JsonNode list = Api.call(port, alice, "GET", "/api/decision-signals?limit=50");
        JsonNode buyRow = byReportInSignals(list, "rpt-good");
        JsonNode watchRow = byReportInSignals(list, "rpt-watch");
        // 基准收 = D1 前复权收；buy 全程上行 → 1/3/5 日视野全 hit
        assertThat(buyRow.get("base_close").asDouble()).isEqualTo(11.0);
        assertThat(buyRow.at("/eval_1d/hit").asBoolean()).isTrue();
        assertThat(buyRow.at("/eval_1d/ret_pct").asDouble()).isCloseTo(
                (12.0 - 11.0) / 11.0 * 100, offset(1e-3));
        assertThat(buyRow.at("/eval_5d/hit").asBoolean()).isTrue();
        assertThat(buyRow.get("eval_10d").isNull()).isTrue();   // 视野未到，不造值
        assertThat(buyRow.get("eval_status").asText()).isEqualTo("partial");
        // 抽取校验：score 越界置 null、非法置信度置 null；止损缺失被护栏回填（锚=进场价 11）
        assertThat(buyRow.get("score").isNull()).isTrue();
        assertThat(buyRow.get("confidence").isNull()).isTrue();
        assertThat(buyRow.get("stop_backfilled").asBoolean()).isTrue();
        assertThat(buyRow.get("stop_price").asDouble()).isEqualTo(11.0 * 0.97, offset(0.01));
        // watch：ret/close 如实回填，hit 恒 null（不参与统计）
        assertThat(watchRow.at("/eval_1d/hit").isNull()).isTrue();
        assertThat(watchRow.at("/eval_1d/close").asDouble()).isGreaterThan(0);

        // Beta 统计：action=buy 的两条（rpt-good + 夹分后保留 buy 的 rpt-clamp）各 3 视野
        // 全 hit → hits=6 misses=0 → weight ∈ (1.0, 1.2]；watch 信号 hit 恒 null → 零样本
        JsonNode stats = list.at("/body/stats");
        JsonNode buyStat = statOf(stats, "buy");
        assertThat(buyStat.get("hits").asInt()).isEqualTo(6);
        assertThat(buyStat.get("misses").asInt()).isZero();
        assertThat(buyStat.get("weight").asDouble()).isStrictlyBetween(1.0, 1.21);
        JsonNode watchStat = statOf(stats, "watch");
        assertThat(watchStat.get("sample").asInt()).isZero();
        assertThat(watchStat.get("weight").asDouble()).isEqualTo(1.0);
    }

    /**
     * [M25-P1] 四价触达契约（M18-P1/P2 的 HTTP 面锚定）：
     * <ul>
     *   <li>行级：buy 且三价在盘 → eval_Nd 带 four_price；watch → 键缺如实；</li>
     *   <li>判定：跳空高开越过 entry（low &gt; entry）→ entry_touched=false（区间
     *       覆盖语义，不猜回落）；target1 首发命中日 = 相对基准的交易日均偏移；</li>
     *   <li>统计：sample 为四价块总数，target1/stop 触达率与 stop 先行占比纯计数。</li>
     * </ul>
     * 种子（6 交易日单调上行）：BUY_SYM 11→16、WATCH_SYM 8.5→11，high=close+0.1、
     * low=close-0.2。rpt-good（entry 11 / 回填止损 10.67 / target1 13 / target2 14）
     * 三日窗口内 stop 与 entry 均未触、target1 于偏移 2 命中；rpt-clamp（entry 12 /
     * 回填止损 11.64 / target1 15）首日 low 8.8 即破止损、entry 从未被覆盖。
     */
    @Test
    @Order(5)
    void fourPriceTouchContract() throws Exception {
        JsonNode list = Api.call(port, alice, "GET", "/api/decision-signals?limit=50");
        JsonNode buyRow = byReportInSignals(list, "rpt-good");
        JsonNode watchRow = byReportInSignals(list, "rpt-watch");

        // 1 日窗口：low 11.8 > entry 11 → 跳空未覆盖，entry_touched=false 如实
        JsonNode fp1 = buyRow.at("/eval_1d/four_price");
        assertThat(fp1.isObject()).isTrue();
        assertThat(fp1.get("entry_touched").asBoolean()).isFalse();
        assertThat(fp1.has("stop_hit")).isFalse();      // 未触达 → 键缺不造 false
        assertThat(fp1.has("first_touch")).isFalse();

        // 3 日窗口：high 13.1 ≥ target1 13 → 偏移 2 命中；target2 缺价 → 键缺
        JsonNode fp3 = buyRow.at("/eval_3d/four_price");
        assertThat(fp3.get("target1_hit").asBoolean()).isTrue();
        assertThat(fp3.get("target1_day").asInt()).isEqualTo(2);
        assertThat(fp3.has("target2_hit")).isFalse();    // target_2 未给 → 键缺不造 false
        assertThat(fp3.get("first_touch").asText()).isEqualTo("target1");
        assertThat(fp3.get("entry_touched").asBoolean()).isFalse();

        // watch 无方向 → four_price 整键缺（不造 false）
        assertThat(watchRow.at("/eval_1d").has("four_price")).isFalse();

        // 统计块：6 个四价块（两条 buy 各 1/3/5 日视野）
        JsonNode fpStats = list.at("/body/stats/four_price");
        assertThat(fpStats.get("sample").asInt()).isEqualTo(6);
        assertThat(fpStats.get("target1_touch_rate").asDouble()).isCloseTo(2 / 6.0, offset(1e-3));
        assertThat(fpStats.get("stop_touch_rate").asDouble()).isCloseTo(3 / 6.0, offset(1e-3));
        // rpt-clamp 的 3 个 stop 块均为「单边 stop」→ 先行占比 100%
        assertThat(fpStats.get("stop_first_ratio").asDouble()).isEqualTo(1.0);
        // 纯计数呈现，不回流 Beta 权重（权重仍由 hit/miss 计数决定）
        assertThat(statOf(list.at("/body/stats"), "buy").get("weight").asDouble())
                .isStrictlyBetween(1.0, 1.21);
    }

    private static JsonNode entryOf(JsonNode listResp, String symbol) {        for (JsonNode s : listResp.at("/body/signals")) {
            if (symbol.equals(s.get("symbol").asText())) {
                return s;
            }
        }
        return null;
    }

    private static JsonNode statOf(JsonNode stats, String action) {
        for (JsonNode a : stats.at("/actions")) {
            if (action.equals(a.get("action").asText())) {
                return a;
            }
        }
        return null;
    }

    private static AnalysisReport report(AnalysisReport.DecisionSignalCard signal) {
        return new AnalysisReport("2026-07-01", "盘后", "s", null, null, signal, null);
    }
}
