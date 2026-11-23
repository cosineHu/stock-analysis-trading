package com.cosine.stock;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoFundClient;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * M32：移动端消费面里此前<b>零 HTTP 契约</b>的两族——ETF 看板与基金三端点，
 * 外加 push 设备清单（只在 PushSettingsFlowTest 的 sendTest 链里被间接触发过，
 * 清单面本身零断言）。
 *
 * <p>为什么挑它们：{@code scripts/dev/acceptance-coverage.py} 报 143 条零覆盖，
 * 但绝大多数是桌面设置面/管理面（UI 消费、由 vendor tsc 与 LIVE 守线兜着）。
 * 移动端 {@code frontend/mobile/src/api/*} 真实调用的路径里，只有
 * {@code /api/etf/board}（etf.ts）、{@code /api/fund/nav|snapshot}（fund.ts）、
 * {@code /api/settings/push/subscriptions}（push.ts）三个是**移动端用户直接看到
 * 的页面**且无任何 FlowTest 锚点——用户点开 ETF 看板/基金卡/设置页设备清单，
 * 后端契约零回归防护。
 *
 * <p>M33 增补：{@code /api/fund/holdings}（定期披露重仓股）——移动端 FundPage
 * 新增持仓面的配套契约（投影规则：无名行剔除 / rank 0→null / publish 取行集最大；
 * 场外 3002 → degraded 不以相近基金替代）。
 *
 * <p>两个契约细节在本类被钉死：
 * <ul>
 *   <li><b>etf/board 是登录面</b>（WebSecurityConfig permitAll 白名单里没有它，
 *       而 fund/* 三条都在）——同一份「行情只读面」鉴权口径不对称，如实断言
 *       现状而非假设；</li>
 *   <li><b>fund 的 degraded 语义</b>：上游 3004（场外基金无场内行情）→ HTTP 200
 *       + degraded=true + note 转写，<b>不是</b> 4xx/5xx；参数非法才 400（FUND-001）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FundAndEtfBoardFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final LocalDate ETF_D1 = LocalDate.of(2026, 7, 6);
    static final LocalDate ETF_D2 = LocalDate.of(2026, 7, 7);

    static final String ETF_A = "510300.SH";     // 目录 + 两日行情 → change_pct 手算
    static final String ETF_B = "510500.SH";     // 目录有、行情缺 → 行情列 null
    static final String ETF_ORPHAN = "999999.SH"; // 行情有、目录缺 → name=null 追加

    static final String FUND_OPEN = "510300.SH";   // 场内 ETF：三面全有真值
    static final String FUND_OTC = "000001.OF";    // 场外：快照 3004 → degraded

    static final Path dataDir;

    static {
        try {
            dataDir = Files.createTempDirectory("fund-etf-flow-data");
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
        // 有 key = 走到 @Primary 桩 client（无 key 降级面由 FundQryExeTest 单测覆盖：
        // 单 Spring 上下文限制，两形态无法在同类内共存——heatmap 同款取舍）
        registry.add("FUYAO_API_KEY", () -> "test-key");
    }

    /** 基金上游桩：按 thscode 路由，避免 TTL memo 跨用例污染（同 key 只调一次上游）。 */
    @TestConfiguration
    static class Stubs {

        static final AtomicReference<String> lastNavRange = new AtomicReference<>();

        @Bean
        @Primary
        FuyaoFundClient stubFuyaoFund() {
            return new FuyaoFundClient(null, null) {
                @Override
                public Optional<JsonNode> profileDetail(String apiKey, FundType fundType, String thscode) {
                    return tree("{\"timestamp\": 1786377600000, \"item\": [{"
                            + "\"thscode\": \"" + thscode + "\", \"ticker\": \"510300\","
                            + " \"fund_name\": \"沪深300ETF\", \"estab_date\": 1351699200000,"
                            + " \"mgmt_name\": \"示例基金\", \"manager_name\": \"张三\","
                            + " \"fund_scale\": 1234.56, \"unit_nav\": 4.1,"
                            + " \"manager_info\": ["
                            + "   {\"manager_name\": \"张三\", \"tenure_return_pct\": 12.5, \"tenure_days\": 800},"
                            // 无名经理行必须被剔除（不造「未知经理」）
                            + "   {\"manager_name\": \"\", \"tenure_return_pct\": 9.9, \"tenure_days\": 10}"
                            + "]}]}");
                }

                @Override
                public Optional<JsonNode> nav(String apiKey, FundType fundType, String thscode,
                                              String range, String navType) {
                    lastNavRange.set(range);
                    return tree("{\"timestamp\": 1786377600000, \"item\": ["
                            // 真实上游实测形态：nav_date 为毫秒时间戳 → 归一 CN 日历日
                            + "{\"nav_date\": 1786377600000, \"unit_nav\": 1.234, \"adj_nav\": 2.345},"
                            // 未返回列如实 null（不补零）
                            + "{\"nav_date\": 1786000000000, \"unit_nav\": 1.2}"
                            + "]}");
                }

                @Override
                public Optional<JsonNode> marketSnapshot(String apiKey, String thscode) {
                    if (FUND_OTC.equals(thscode)) {
                        throw FuyaoException.callerError(3004, "fund type not supported", "req-3004");
                    }
                    return tree("{\"timestamp\": 1786377600000, \"item\": [{"
                            + "\"thscode\": \"" + thscode + "\", \"ticker\": \"510300\","
                            + " \"last_price\": 4.12, \"open_price\": 4.05, \"high_price\": 4.15,"
                            + " \"low_price\": 4.02, \"prev_price\": 4.10, \"price_change\": 0.02,"
                            + " \"price_change_ratio_pct\": 0.49, \"volume\": 12345678,"
                            + " \"turnover\": 50800000.0, \"turnover_ratio_pct\": 1.1}]}");
                }

                /** M33：场内基金披露两行 + 一行无名 + 一行 rank=0；场外 empty = 3002 暂无披露。
                 *  M36：桩值改真数据形态——concentration_ratio 是 0–1 比率（生产实证
                 *  510300.SH：conc=0.232 / 股票仓位 22.51%），不是百分数；契约 = 透传，
                 *  单位换算是消费方（前端）职责。 */
                @Override
                public Optional<JsonNode> portfolioHoldings(String apiKey, FundType fundType,
                                                            String thscode) {
                    if (FUND_OTC.equals(thscode)) {
                        return Optional.empty();
                    }
                    return tree("{\"thscode\": \"" + thscode + "\","
                            + " \"total_stock_ratio_pct\": 88.66, \"main_industry\": \"金融\","
                            + " \"concentration_ratio\": 0.452, \"item\": ["
                            + "{\"stock_name\": \"贵州茅台\", \"thscode\": \"600519.SH\","
                            + "  \"hold_ratio\": 9.87, \"security_market_value_rate_pct\": 10.5,"
                            + "  \"period_increase_rate_pct\": 12.3, \"investment_rank\": 1,"
                            + "  \"publish_date_ms\": 1786377600000},"
                            + "{\"stock_name\": \"宁德时代\", \"thscode\": \"300750.SZ\","
                            + "  \"hold_ratio\": 8.21, \"period_increase_rate_pct\": -5.4,"
                            + "  \"investment_rank\": 0, \"publish_date_ms\": 1786204800000},"
                            // 无名行必须被剔除（不造「未知股票」）
                            + "{\"stock_name\": \"\", \"thscode\": \"000000.SZ\","
                            + "  \"hold_ratio\": 5.0, \"investment_rank\": 3,"
                            + "  \"publish_date_ms\": 1786000000000}]}");
                }
            };
        }

        Optional<JsonNode> tree(String json) {
            try {
                return Optional.of(new ObjectMapper().readTree(json));
            } catch (Exception e) {
                return Optional.empty();
            }
        }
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
    @Qualifier("parquetEtfEnrichedRepository")
    ParquetEnrichedRepository etfEnrichedRepository;

    @Autowired
    @Qualifier("parquetEtfInstrumentsRepository")
    ParquetInstrumentsRepository etfInstrumentsRepository;

    HttpClient alice;

    /** P-256 未压缩点（0x04 前缀 + 64B）与 16B auth，形态合法即可（不真投递）。 */
    static String p256dh() {
        byte[] point = new byte[65];
        point[0] = 0x04;
        for (int i = 1; i < point.length; i++) {
            point[i] = (byte) (i * 7);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(point);
    }

    static String auth() {
        byte[] secret = new byte[16];
        for (int i = 0; i < secret.length; i++) {
            secret[i] = (byte) (0x20 + i);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    @BeforeAll
    void seedEtfBoardAndLogin() throws Exception {
        seedEtf(etfEnrichedRepository, ETF_D1, 4.0);
        seedEtf(etfEnrichedRepository, ETF_D2, 4.1);
        etfEnrichedRepository.upsert(List.of(enriched(ETF_ORPHAN, ETF_D2, 10.0)));
        etfInstrumentsRepository.upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        ETF_A, "沪深300ETF", "510300", "SH", "etf"),
                new ParquetInstrumentsRepository.InstrumentRow(
                        ETF_B, "中证500ETF", "510500", "SH", "etf")));
        alice = Api.loginClient(port, "m32fe");
    }

    static void seedEtf(ParquetEnrichedRepository repo, LocalDate date, double close) {
        repo.upsert(List.of(enriched(ETF_A, date, close)));
    }

    static EnrichedRow enriched(String symbol, LocalDate date, double close) {
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, close * 1.01,
                close * 0.99, close, 1_000_000.0, close * 1.0e7);
        return EnrichedRow.builder(raw, raw).build();
    }

    // ---------------------------------------------------------------- etf/board

    /** 登录面（白名单不含 etf/board，与 fund/* 的公共只读口径不对称——如实断言）。 */
    @Test
    @Order(1)
    void etfBoardRequiresLogin() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET", "/api/etf/board").get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void etfBoardJoinsDirectoryAndHonestNulls() throws Exception {
        JsonNode resp = Api.call(port, alice, "GET", "/api/etf/board");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        // 裸投影无 COLA 信封（ADR-0009 workbench 查询面）
        assertThat(body.has("as_of")).isTrue();
        assertThat(body.get("as_of").asText()).isEqualTo(ETF_D2.toString());
        assertThat(body.get("total").asLong()).isEqualTo(3);

        JsonNode rows = body.get("rows");
        assertThat(rows.size()).isEqualTo(3);
        // symbol 稳定升序
        assertThat(rows.get(0).get("symbol").asText()).isEqualTo(ETF_A);
        assertThat(rows.get(1).get("symbol").asText()).isEqualTo(ETF_B);
        assertThat(rows.get(2).get("symbol").asText()).isEqualTo(ETF_ORPHAN);

        JsonNode a = rows.get(0);
        assertThat(a.get("name").asText()).isEqualTo("沪深300ETF");
        assertThat(a.get("close").asDouble()).isEqualTo(4.1);
        // change_pct 百分数口径：(4.1 − 4.0) / 4.0 × 100
        assertThat(a.get("change_pct").asDouble()).isEqualTo(2.5, within(1e-9));
        assertThat(a.get("volume").asDouble()).isEqualTo(1_000_000.0);
        assertThat(a.get("amount").asDouble()).isEqualTo(4.1e7, within(1.0));

        // 目录有而行情缺：行情列如实 null（不补零）
        JsonNode b = rows.get(1);
        assertThat(b.get("name").asText()).isEqualTo("中证500ETF");
        assertThat(b.get("close").isNull()).isTrue();
        assertThat(b.get("change_pct").isNull()).isTrue();
        assertThat(b.get("volume").isNull()).isTrue();

        // 行情有而目录缺：name=null 追加，不静默丢弃已同步标的
        JsonNode orphan = rows.get(2);
        assertThat(orphan.get("name").isNull()).isTrue();
        assertThat(orphan.get("close").asDouble()).isEqualTo(10.0);
        // 无次新分区 → change_pct 无基线，如实 null
        assertThat(orphan.get("change_pct").isNull()).isTrue();
    }

    // ---------------------------------------------------------------- fund

    /** 基金三面为公共只读面（permitAll GET）——匿名可用是用户体系 v2 的既定口径。 */
    @Test
    @Order(3)
    void fundEndpointsArePubliclyReadable() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET",
                "/api/fund/profile?code=" + FUND_OPEN).get("status").asInt()).isEqualTo(200);
    }

    @Test
    @Order(4)
    void fundProfileProjectsUpstreamWithSnakeKeys() throws Exception {
        JsonNode resp = Api.call(port, alice, "GET", "/api/fund/profile?code=" + FUND_OPEN);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        // 顶层六键（controller 裸投影，键序固定）
        assertThat(body.get("degraded").asBoolean()).isFalse();
        assertThat(body.get("code").asText()).isEqualTo(FUND_OPEN);
        assertThat(body.get("thscode").asText()).isEqualTo(FUND_OPEN);
        assertThat(body.get("fund_type").asText()).isEqualTo("exchange");
        assertThat(body.get("note").isNull()).isTrue();
        assertThat(body.has("profile")).isTrue();

        JsonNode profile = body.get("profile");
        assertThat(profile.get("fund_name").asText()).isEqualTo("沪深300ETF");
        assertThat(profile.get("estab_date_ms").asLong()).isEqualTo(1351699200000L);
        assertThat(profile.get("mgmt_name").asText()).isEqualTo("示例基金");
        assertThat(profile.get("manager_name").asText()).isEqualTo("张三");
        assertThat(profile.get("fund_scale").asDouble()).isEqualTo(1234.56);
        assertThat(profile.get("unit_nav").asDouble()).isEqualTo(4.1);

        // 无名经理行剔除（不造「未知经理」）
        JsonNode managers = profile.get("managers");
        assertThat(managers.size()).isEqualTo(1);
        assertThat(managers.get(0).get("manager_name").asText()).isEqualTo("张三");
        assertThat(managers.get(0).get("tenure_return_pct").asDouble()).isEqualTo(12.5);
        assertThat(managers.get(0).get("tenure_days").asLong()).isEqualTo(800);
    }

    /** days→上游固定枚举就近映射 + 毫秒 nav_date 归一 CN 日历日 + 未返回列 null。 */
    @Test
    @Order(5)
    void fundNavMapsDaysToRangeAndNormalizesDate() throws Exception {
        JsonNode resp = Api.call(port, alice, "GET",
                "/api/fund/nav?code=" + FUND_OPEN + "&days=30");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        // 30 天 → month（≤31）；range 由 exe 映射到上游固定枚举（不对外投影，
        // 移动端 FundNavResp 只有 points——契约如此，故断桩捕获值）
        Stubs.lastNavRange.set(null);
        Api.call(port, alice, "GET", "/api/fund/nav?code=" + FUND_OPEN + "&days=90");   // → tmonth
        assertThat(Stubs.lastNavRange.get()).isEqualTo("tmonth");
        Api.call(port, alice, "GET", "/api/fund/nav?code=" + FUND_OPEN + "&days=200");  // → year
        assertThat(Stubs.lastNavRange.get()).isEqualTo("year");

        JsonNode body = Api.call(port, alice, "GET",
                "/api/fund/nav?code=" + FUND_OPEN + "&days=30").get("body");
        assertThat(body.get("degraded").asBoolean()).isFalse();
        // 注意：points 是 NavPoint 数组本身（controller 取 view.body().points()），
        // 不是 {range, points} 对象——range 不对外投影
        JsonNode points = body.get("points");
        assertThat(points.isArray()).isTrue();
        assertThat(points.size()).isEqualTo(2);
        // 毫秒时间戳 → CN 日历日（1786377600000 = 2026-08-11 Asia/Shanghai）
        assertThat(points.get(0).get("nav_date").asText()).isEqualTo("2026-08-11");
        assertThat(points.get(0).get("unit_nav").asDouble()).isEqualTo(1.234);
        assertThat(points.get(0).get("adj_nav").asDouble()).isEqualTo(2.345);
        // 未返回列如实 null，不补零
        assertThat(points.get(1).get("nav_date").asText()).isEqualTo("2026-08-06");
        assertThat(points.get(1).get("adj_nav").isNull()).isTrue();
    }

    /** 场外基金 3004 → 200 + degraded + note 转写（绝不 5xx、不重试）。 */
    @Test
    @Order(6)
    void fundSnapshotDegradesForOtcFundInsteadOfFailing() throws Exception {
        JsonNode resp = Api.call(port, alice, "GET",
                "/api/fund/snapshot?code=" + FUND_OTC + "&type=otc");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("degraded").asBoolean()).isTrue();
        assertThat(body.get("snapshot").isNull()).isTrue();
        assertThat(body.get("fund_type").asText()).isEqualTo("otc");
        assertThat(body.get("note").asText())
                .contains("3004")
                .contains("该基金类型不支持该能力");
    }

    @Test
    @Order(7)
    void fundSnapshotProjectsMarketRowForExchangeFund() throws Exception {
        JsonNode body = Api.call(port, alice, "GET",
                "/api/fund/snapshot?code=" + FUND_OPEN).get("body");
        assertThat(body.get("degraded").asBoolean()).isFalse();
        JsonNode snapshot = body.get("snapshot");
        assertThat(snapshot.get("last_price").asDouble()).isEqualTo(4.12);
        assertThat(snapshot.get("price_change").asDouble()).isEqualTo(0.02);
        assertThat(snapshot.get("price_change_ratio_pct").asDouble()).isEqualTo(0.49);
        assertThat(snapshot.get("volume").asLong()).isEqualTo(12345678L);
        assertThat(snapshot.get("turnover").asDouble()).isEqualTo(50800000.0);
        assertThat(snapshot.get("turnover_ratio_pct").asDouble()).isEqualTo(1.1);
    }

    /** 参数非法 fail-closed 400（FUND-001）——三面同源校验。 */
    @Test
    @Order(8)
    void fundParamValidationFailsClosed() throws Exception {
        for (String path : List.of(
                "/api/fund/profile?code=",                       // 缺 code
                "/api/fund/profile?code=abc",                    // 非 6 位数字
                "/api/fund/profile?code=" + FUND_OPEN + "&type=bond",  // 枚举外
                "/api/fund/nav?code=" + FUND_OPEN + "&days=0",         // 下界外
                "/api/fund/nav?code=" + FUND_OPEN + "&days=5000",      // 上界外
                "/api/fund/nav?code=" + FUND_OPEN + "&days=abc")) {    // 非整数
            JsonNode resp = Api.call(port, alice, "GET", path);
            assertThat(resp.get("status").asInt()).as(path).isEqualTo(400);
            assertThat(resp.at("/body/errCode").asText()).as(path).isEqualTo("FUND-001");
        }
    }

    // ------------------------------------------------- --- push/subscriptions

    /** 设置页设备清单：登录后才可读，且密钥材料绝不回显（VO 只有 id/endpoint/createdAt）。 */
    @Test
    @Order(9)
    void pushSubscriptionsListOwnDevicesWithoutKeyMaterial() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET",
                "/api/settings/push/subscriptions").get("status").asInt()).isEqualTo(401);

        String deviceA = "http://127.0.0.1:9/push/device-a";
        String deviceB = "http://127.0.0.1:9/push/device-b";
        for (String endpoint : List.of(deviceA, deviceB)) {
            JsonNode created = Api.call(port, alice, "POST", "/api/settings/push/subscribe",
                    "{\"endpoint\":\"" + endpoint + "\",\"keys\":{\"p256dh\":\"" + p256dh()
                            + "\",\"auth\":\"" + auth() + "\"}}");
            assertThat(created.get("status").asInt()).isEqualTo(200);
        }

        JsonNode resp = Api.call(port, alice, "GET", "/api/settings/push/subscriptions");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode data = resp.at("/body/data");
        assertThat(data.size()).isEqualTo(2);
        List<String> endpoints = List.of(
                data.get(0).get("endpoint").asText(), data.get(1).get("endpoint").asText());
        assertThat(endpoints).containsExactlyInAnyOrder(deviceA, deviceB);
        // VO 三键（id/endpoint/created_at）；密钥不回显
        for (JsonNode row : data) {
            assertThat(row.get("id").asLong()).isPositive();
            // M110：契约键 snake（此前按组件名 createdAt 输出，测试也跟着按 camel 锁着
            // ——实现与测试读同一套名字，所以这条断言从来没拦住漂移）
            assertThat(row.get("created_at").asText()).isNotBlank();
            assertThat(row.has("p256dh")).isFalse();
            assertThat(row.has("auth")).isFalse();
        }
        assertThat(data.toString()).doesNotContain(p256dh());
    }

    // ---------------------------------------------------------------- fund/holdings

    /**
     * M33：定期披露重仓股投影——无名行剔除、investment_rank 0→null、
     * publish_date_ms 取行集最大（披露口径日期）、键全 snake_case。
     * 与三面同为公共只读（permitAll GET）。
     */
    @Test
    @Order(10)
    void fundHoldingsProjectDisclosureWithSnakeKeys() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET", "/api/fund/holdings?code=" + FUND_OPEN)
                .get("status").asInt()).isEqualTo(200);

        JsonNode body = Api.call(port, alice, "GET",
                "/api/fund/holdings?code=" + FUND_OPEN).get("body");
        assertThat(body.get("degraded").asBoolean()).isFalse();
        assertThat(body.get("fund_type").asText()).isEqualTo("exchange");
        assertThat(body.get("note").isNull()).isTrue();

        JsonNode holdings = body.get("holdings");
        assertThat(holdings.get("thscode").asText()).isEqualTo(FUND_OPEN);
        assertThat(holdings.get("total_stock_ratio_pct").asDouble()).isEqualTo(88.66);
        assertThat(holdings.get("main_industry").asText()).isEqualTo("金融");
        // 0–1 比率透传（M36 单位钉死：消费方换算 ×100，后端不替前端做单位决定）
        assertThat(holdings.get("concentration_ratio").asDouble()).isEqualTo(0.452);
        // 披露日期 = 行集 publish_date_ms 最大（非首行）
        assertThat(holdings.get("publish_date_ms").asLong()).isEqualTo(1786377600000L);

        JsonNode rows = holdings.get("rows");
        assertThat(rows.size()).isEqualTo(2);   // 无名行剔除
        JsonNode row0 = rows.get(0);
        assertThat(row0.get("stock_name").asText()).isEqualTo("贵州茅台");
        assertThat(row0.get("thscode").asText()).isEqualTo("600519.SH");
        assertThat(row0.get("hold_ratio").asDouble()).isEqualTo(9.87);
        assertThat(row0.get("security_market_value_rate_pct").asDouble()).isEqualTo(10.5);
        assertThat(row0.get("period_increase_rate_pct").asDouble()).isEqualTo(12.3);
        assertThat(row0.get("investment_rank").asInt()).isEqualTo(1);
        // 未披露列如实 null + rank 0 → null（上游 0 = 未排名，不是第 0 名）
        JsonNode row1 = rows.get(1);
        assertThat(row1.get("security_market_value_rate_pct").isNull()).isTrue();
        assertThat(row1.get("period_increase_rate_pct").asDouble()).isEqualTo(-5.4);
        assertThat(row1.get("investment_rank").isNull()).isTrue();
    }

    /** 场外 3002（暂无披露）→ 200 + degraded + note 声明不以相近基金替代。 */
    @Test
    @Order(11)
    void fundHoldingsDegradeWhenNoDisclosure() throws Exception {
        JsonNode resp = Api.call(port, alice, "GET",
                "/api/fund/holdings?code=" + FUND_OTC + "&type=otc");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode body = resp.get("body");
        assertThat(body.get("degraded").asBoolean()).isTrue();
        assertThat(body.get("holdings").isNull()).isTrue();
        assertThat(body.get("note").asText())
                .contains("3002")
                .contains("不以相近基金替代");
    }
}