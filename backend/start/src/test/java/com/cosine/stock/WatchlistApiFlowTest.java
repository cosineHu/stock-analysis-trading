package com.cosine.stock;

import com.cosine.stock.app.realtime.executor.SnapshotCache;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.SnapshotQuote;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * S1（票 M3-01）：watchlist 自选族 HTTP 端到端（api-contract §2.4 全核心端点）——
 * 形状逐键对齐（{symbols}/{groups}/{added}/{removed}/{quotes}/{rows,as_of,elapsed_ms}）、
 * 裸代码归一（600001 → 600001.SH）、重复添加幂等（保留分组 + note 重写 + 提前 +
 * added 只数净新增）、置顶语义、分组族（建/改/重排/删组级联摘标签/清组）、
 * 多值成员关系（空数组 = 未分组）、quotes 快照缓存供数（缺源 null 不补零）、
 * enriched M2 行路径（自选为主表缺行 null + ext_columns 白名单 400）、
 * 未登录 401、A/B 用户数据严格隔离、路径定位不存在 404（TSP KeyError）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WatchlistApiFlowTest {

    static final ObjectMapper JSON = new ObjectMapper();

    // @DynamicPropertySource 求值早于 @TempDir 注入，须自行建临时目录
    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("watchlist-s1-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.data.fuyao.base-url", () -> "http://127.0.0.1:1");
        // 行情轮询指不可路由地址：quotes 断言只依赖测试手工种入的快照缓存（hermetic）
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
    SnapshotCache snapshotCache;

    static final List<LocalDate> DAYS = tradingDays();
    static final LocalDate LAST = DAYS.get(DAYS.size() - 1);

    static final String STREAK = "600001.SH";   // 末 2 日 1/2 板
    static final String PLAIN_A = "000001.SZ";
    static final String PLAIN_B = "300001.SZ";
    static final String MISSING = "830001.BJ";  // 不在 enriched 的自选（LEFT JOIN null 行）

    HttpClient alice;
    HttpClient bob;

    @BeforeAll
    void seedAndLogin() throws Exception {
        seedEnriched();
        alice = Api.loginClient(port, "walice");
        bob = Api.loginClient(port, "wbob");
    }

    static List<LocalDate> tradingDays() {
        List<LocalDate> days = new ArrayList<>();
        LocalDate day = LocalDate.of(2026, 7, 1);   // 周三开始
        while (days.size() < 6) {
            if (day.getDayOfWeek().getValue() <= 5) {
                days.add(day);
            }
            day = day.plusDays(1);
        }
        return days;
    }

    /** enriched 直写种子：3 标的 × 6 交易日（STREAK 末 2 日 1/2 板；BJ 缺席）。 */
    void seedEnriched() {
        List<EnrichedRow> rows = new ArrayList<>();
        for (int i = 1; i <= DAYS.size(); i++) {
            LocalDate date = DAYS.get(i - 1);
            int streak = i >= DAYS.size() - 1 ? i - (DAYS.size() - 2) : 0;
            rows.add(row(STREAK, date, i,
                    streak > 0 ? 10.0 * Math.pow(1.1, streak) : 10.0, streak));
            rows.add(row(PLAIN_A, date, i, 8.0 + i * 0.02, 0));
            rows.add(row(PLAIN_B, date, i, 15.0 + i * 0.05, 0));
        }
        enrichedRepository.upsert(rows);
    }

    private static EnrichedRow row(String symbol, LocalDate date, int i, double close, int streak) {
        double high = streak > 0 ? close : close * 1.01;
        KlineRow raw = new KlineRow(symbol, date, close * 0.995, high, close * 0.99,
                close, 1_000_000.0, 5e8);
        return EnrichedRow.builder(raw, raw)
                .streaks(new LimitStreak(streak, 0))
                .turnoverRate(5.0)
                .build();
    }

    List<String> symbolOrder(JsonNode resp) {
        List<String> out = new ArrayList<>();
        resp.at("/body/symbols").forEach(s -> out.add(s.get("symbol").asText()));
        return out;
    }

    JsonNode entryOf(JsonNode resp, String symbol) {
        for (JsonNode entry : resp.at("/body/symbols")) {
            if (symbol.equals(entry.get("symbol").asText())) {
                return entry;
            }
        }
        return null;
    }

    // ------------------------------------------------------------- 鉴权 + 空态

    @Test
    @Order(1)
    void unauthenticatedRejected() throws Exception {
        HttpClient anon = HttpClient.newBuilder().build();
        assertThat(Api.call(port, anon, "GET", "/api/watchlist", null).get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "POST", "/api/watchlist", "{\"symbol\":\"600001\"}")
                .get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "DELETE", "/api/watchlist", null).get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "GET", "/api/watchlist/groups", null).get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "GET", "/api/watchlist/quotes", null).get("status").asInt()).isEqualTo(401);
        assertThat(Api.call(port, anon, "GET", "/api/watchlist/enriched", null).get("status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void emptyShapes() throws Exception {
        JsonNode list = Api.call(port, alice, "GET", "/api/watchlist", null);
        assertThat(list.get("status").asInt()).isEqualTo(200);
        assertThat(list.at("/body/symbols").size()).isZero();

        JsonNode groups = Api.call(port, alice, "GET", "/api/watchlist/groups", null);
        assertThat(groups.get("status").asInt()).isEqualTo(200);
        assertThat(groups.at("/body/groups").size()).isZero();

        // 空自选 → quotes/enriched 空集不报错（enriched as_of 不被空自选翻转）
        assertThat(Api.call(port, alice, "GET", "/api/watchlist/quotes", null).at("/body/quotes").size()).isZero();
        JsonNode enriched = Api.call(port, alice, "GET", "/api/watchlist/enriched", null);
        assertThat(enriched.get("status").asInt()).isEqualTo(200);
        assertThat(enriched.at("/body/rows").size()).isZero();
        assertThat(enriched.at("/body/as_of").isNull()).isTrue();
        assertThat(enriched.at("/body/elapsed_ms").asLong()).isGreaterThanOrEqualTo(0);
    }

    // ------------------------------------------------------------- 自选 CRUD

    @Test
    @Order(3)
    void addBareCodeNormalizationAndIdempotentReAdd() throws Exception {
        // 裸 6 位代码 → thscode canonical 入库/出参
        JsonNode add = Api.call(port, alice, "POST", "/api/watchlist",
                "{\"symbol\":\"600001\",\"note\":\"核心\",\"group_id\":null}");
        assertThat(add.get("status").asInt()).isEqualTo(200);
        assertThat(add.at("/body/symbols").size()).isEqualTo(1);
        JsonNode entry = add.at("/body/symbols/0");
        assertThat(entry.get("symbol").asText()).isEqualTo(STREAK);
        assertThat(entry.get("note").asText()).isEqualTo("核心");
        assertThat(entry.get("added_at").isTextual()).isTrue();   // DB now() 回读，非 null
        // 名称面（用户反馈 2026-09-13）：instruments 目录有真名则返回文本，无则 null
        assertThat(entry.get("name") == null
                || (entry.get("name").isTextual() && !entry.get("name").asText().isBlank())).isTrue();
        assertThat(entry.at("/group_ids").size()).isZero();       // 空数组 = 未分组

        // 不合法代码 fail-closed 400
        JsonNode bad = Api.call(port, alice, "POST", "/api/watchlist", "{\"symbol\":\"ABC\",\"note\":\"\"}");
        assertThat(bad.get("status").asInt()).isEqualTo(400);
        assertThat(bad.at("/body/errCode").asText()).isEqualTo("WATCHLIST-001");

        // 重复添加幂等：不新增行、note 重写、位置提前、added 不计
        JsonNode reAdd = Api.call(port, alice, "POST", "/api/watchlist",
                "{\"symbol\":\"600001.SH\",\"note\":\"改注\",\"group_id\":null}");
        assertThat(reAdd.get("status").asInt()).isEqualTo(200);
        assertThat(reAdd.at("/body/symbols").size()).isEqualTo(1);
        assertThat(reAdd.at("/body/symbols/0/note").asText()).isEqualTo("改注");
        assertThat(reAdd.at("/body/symbols/0/added_at").isTextual()).isTrue(); // 重加刷新回读
        assertThat(symbolOrder(reAdd)).containsExactly(STREAK);

        // 批内去重：同标的重复出现只算一份（第二个视作既有）
        JsonNode dup = Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"symbols\":[\"600001\",\"600001\"],\"note\":\"\",\"group_id\":null,\"group_ids\":null}");
        assertThat(dup.at("/body/added").asInt()).isZero();
        assertThat(dup.at("/body/symbols").size()).isEqualTo(1);

        // DELETE 单条：不存在静默 200（TSP filter 语义）
        JsonNode ghost = Api.call(port, alice, "DELETE", "/api/watchlist/999999.SH", null);
        assertThat(ghost.get("status").asInt()).isEqualTo(200);
        assertThat(symbolOrder(ghost)).containsExactly(STREAK);
    }

    @Test
    @Order(4)
    void batchAddWithGroupsOrderingAndAddedCount() throws Exception {
        JsonNode g1 = Api.call(port, alice, "POST", "/api/watchlist/groups",
                "{\"name\":\"科创板\",\"color\":\"violet\"}");
        assertThat(g1.get("status").asInt()).isEqualTo(200);
        assertThat(g1.at("/body/groups").size()).isEqualTo(1);
        assertThat(g1.at("/body/group/name").asText()).isEqualTo("科创板");
        assertThat(g1.at("/body/group/color").asText()).isEqualTo("violet");
        String sciId = g1.at("/body/group/id").asText();

        JsonNode g2 = Api.call(port, alice, "POST", "/api/watchlist/groups", "{\"name\":\"情绪周期\"}");
        assertThat(g2.at("/body/group/color").asText()).isEqualTo("sky");   // 缺省色
        String emoId = g2.at("/body/group/id").asText();

        // 分组名重复（精确）→ 400；坏颜色 → 400；空名 → 400
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups", "{\"name\":\"科创板\"}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-004");
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups", "{\"name\":\"X\",\"color\":\"pink\"}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-003");
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups", "{\"name\":\"  \"}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-002");

        // 批量加：group_ids 多组通道；TSP 净效果 = 批内末位输入者居首
        JsonNode batch = Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"symbols\":[\"000001\", \"" + PLAIN_B + "\"],\"note\":\"批\",\"group_id\":null,"
                        + "\"group_ids\":[\"" + sciId + "\"]}");
        assertThat(batch.get("status").asInt()).isEqualTo(200);
        assertThat(batch.at("/body/added").asInt()).isEqualTo(2);
        assertThat(symbolOrder(batch)).containsExactly(PLAIN_B, PLAIN_A, STREAK);
        assertThat(entryOf(batch, PLAIN_B).at("/group_ids/0").asText()).isEqualTo(sciId);
        assertThat(entryOf(batch, PLAIN_A).at("/group_ids/0").asText()).isEqualTo(sciId);

        // 无分组加北交所裸代码（首位 8 → .BJ）
        JsonNode bj = Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"symbols\":[\"830001\"],\"note\":\"\",\"group_id\":null,\"group_ids\":null}");
        assertThat(bj.at("/body/added").asInt()).isEqualTo(1);
        assertThat(symbolOrder(bj)).containsExactly(MISSING, PLAIN_B, PLAIN_A, STREAK);
        assertThat(entryOf(bj, MISSING).at("/group_ids").size()).isZero();

        // 重复批加：added 只数净新增（0），既有分组保留
        JsonNode again = Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"symbols\":[\"" + PLAIN_B + "\",\"830001\"],\"note\":\"\",\"group_id\":null,\"group_ids\":null}");
        assertThat(again.at("/body/added").asInt()).isZero();
        assertThat(again.at("/body/symbols").size()).isEqualTo(4);
        assertThat(entryOf(again, PLAIN_B).at("/group_ids/0").asText()).isEqualTo(sciId);

        // 引用不存在的分组（请求体）→ 400
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"symbols\":[\"600002\"],\"note\":\"\",\"group_id\":\"999999\",\"group_ids\":null}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-006");

        // batch 缺 symbols 字段 → fail-closed 400（非 500）
        JsonNode noSymbols = Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"note\":\"\",\"group_id\":null,\"group_ids\":null}");
        assertThat(noSymbols.get("status").asInt()).isEqualTo(400);
        assertThat(noSymbols.at("/body/errCode").asText()).isEqualTo("WATCHLIST-001");

        // note 超上限 / batch 超数量 → 400（廉价护栏，未触库即拒）
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"symbols\":[\"600002\"],\"note\":\"" + "长".repeat(201)
                        + "\",\"group_id\":null,\"group_ids\":null}")
                .get("status").asInt()).isEqualTo(400);
        StringBuilder tooMany = new StringBuilder("{\"symbols\":[");
        for (int i = 0; i < 501; i++) {
            if (i > 0) {
                tooMany.append(',');
            }
            tooMany.append('"').append(String.format("6%05d", i)).append('"');
        }
        tooMany.append("],\"note\":\"\",\"group_id\":null,\"group_ids\":null}");
        JsonNode tooManyResp = Api.call(port, alice, "POST", "/api/watchlist/batch", tooMany.toString());
        assertThat(tooManyResp.get("status").asInt()).isEqualTo(400);
        assertThat(tooManyResp.at("/body/errCode").asText()).isEqualTo("WATCHLIST-001");
        assertThat(Api.call(port, alice, "GET", "/api/watchlist", null).at("/body/symbols").size())
                .isEqualTo(4);   // 两个护栏请求均未落库
    }

    @Test
    @Order(5)
    void topMovesSymbolToFront() throws Exception {
        JsonNode top = Api.call(port, alice, "POST", "/api/watchlist/" + STREAK + "/top", null);
        assertThat(top.get("status").asInt()).isEqualTo(200);
        assertThat(symbolOrder(top)).containsExactly(STREAK, MISSING, PLAIN_B, PLAIN_A);

        // 置顶不存在的标的 → 原样返回（TSP 静默）
        JsonNode ghost = Api.call(port, alice, "POST", "/api/watchlist/999999.SH/top", null);
        assertThat(ghost.get("status").asInt()).isEqualTo(200);
        assertThat(symbolOrder(ghost)).containsExactly(STREAK, MISSING, PLAIN_B, PLAIN_A);
    }

    @Test
    @Order(6)
    void groupMembershipMultiValueSemantics() throws Exception {
        JsonNode groups = Api.call(port, alice, "GET", "/api/watchlist/groups", null);
        String sciId = groups.at("/body/groups/0/id").asText();
        String emoId = groups.at("/body/groups/1/id").asText();

        // 并入单组：多值成员关系，不影响其他分组（PLAIN_B 已属 sci）
        JsonNode joined = Api.call(port, alice, "POST", "/api/watchlist/groups/" + emoId + "/members/" + PLAIN_B, null);
        assertThat(entryOf(joined, PLAIN_B).at("/group_ids").size()).isEqualTo(2);
        assertThat(entryOf(joined, PLAIN_B).at("/group_ids/0").asText()).isEqualTo(sciId);
        assertThat(entryOf(joined, PLAIN_B).at("/group_ids/1").asText()).isEqualTo(emoId);

        // 摘单组标签：标的仍在自选，回落 [sci]
        JsonNode left = Api.call(port, alice, "DELETE",
                "/api/watchlist/groups/" + emoId + "/members/" + PLAIN_B, null);
        assertThat(entryOf(left, PLAIN_B).at("/group_ids").size()).isEqualTo(1);
        assertThat(symbolOrder(left).contains(PLAIN_B)).isTrue();

        // 互斥设定：仅保留此组
        JsonNode exclusive = Api.call(port, alice, "PUT", "/api/watchlist/" + PLAIN_B + "/group",
                "{\"group_id\":\"" + emoId + "\"}");
        assertThat(entryOf(exclusive, PLAIN_B).at("/group_ids").size()).isEqualTo(1);
        assertThat(entryOf(exclusive, PLAIN_B).at("/group_ids/0").asText()).isEqualTo(emoId);

        // 互斥 null = 移出全部分组（空数组 = 未分组）
        JsonNode ungrouped = Api.call(port, alice, "PUT", "/api/watchlist/" + PLAIN_B + "/group",
                "{\"group_id\":null}");
        assertThat(entryOf(ungrouped, PLAIN_B).at("/group_ids").size()).isZero();

        // 成员操作：分组不存在 → 400（TSP _validate_group_id ValueError 先于标的 KeyError）；
        // 标的不存在 → 404；请求体引用不存在分组 → 400
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups/999999/members/" + PLAIN_B, null)
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-006");
        assertThat(Api.call(port, alice, "DELETE", "/api/watchlist/groups/999999/members/" + PLAIN_B, null)
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-006");
        assertThat(Api.call(port, alice, "PUT", "/api/watchlist/999999.SH/group", "{\"group_id\":null}")
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, alice, "PUT", "/api/watchlist/" + PLAIN_B + "/group", "{\"group_id\":\"999999\"}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-006");
    }

    @Test
    @Order(7)
    void groupRenameReorderAndValidation() throws Exception {
        JsonNode groups = Api.call(port, alice, "GET", "/api/watchlist/groups", null);
        String sciId = groups.at("/body/groups/0/id").asText();
        String emoId = groups.at("/body/groups/1/id").asText();

        // 改名 + 改色
        JsonNode renamed = Api.call(port, alice, "PUT", "/api/watchlist/groups/" + sciId,
                "{\"name\":\"科创\",\"color\":\"blue\"}");
        assertThat(renamed.get("status").asInt()).isEqualTo(200);
        assertThat(renamed.at("/body/groups/0/name").asText()).isEqualTo("科创");
        assertThat(renamed.at("/body/groups/0/color").asText()).isEqualTo("blue");

        // 改名不带 color → 保留现值（TSP color or 原值）
        JsonNode keepColor = Api.call(port, alice, "PUT", "/api/watchlist/groups/" + sciId,
                "{\"name\":\"科创版\"}");
        assertThat(keepColor.at("/body/groups/0/color").asText()).isEqualTo("blue");

        // casefold 唯一名
        assertThat(Api.call(port, alice, "PUT", "/api/watchlist/groups/" + emoId, "{\"name\":\"科创版\"}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-004");

        // 超长名（>24）→ 400
        assertThat(Api.call(port, alice, "PUT", "/api/watchlist/groups/" + emoId,
                        "{\"name\":\"" + "长".repeat(25) + "\"}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-002");

        // reorder：数组顺序即定义顺序
        JsonNode reordered = Api.call(port, alice, "PUT", "/api/watchlist/groups/reorder",
                "{\"ordered_ids\":[\"" + emoId + "\",\"" + sciId + "\"]}");
        assertThat(reordered.get("status").asInt()).isEqualTo(200);
        assertThat(reordered.at("/body/groups/0/id").asText()).isEqualTo(emoId);
        assertThat(reordered.at("/body/groups/1/id").asText()).isEqualTo(sciId);

        // reorder 集合不一致 → 400（缺一个 / 未知 id / 重复）
        assertThat(Api.call(port, alice, "PUT", "/api/watchlist/groups/reorder",
                        "{\"ordered_ids\":[\"" + emoId + "\"]}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-005");
        assertThat(Api.call(port, alice, "PUT", "/api/watchlist/groups/reorder",
                        "{\"ordered_ids\":[\"" + emoId + "\",\"999999\"]}")
                .get("status").asInt()).isEqualTo(400);
        // 重复 id（集合相等性检查的第三分支）
        assertThat(Api.call(port, alice, "PUT", "/api/watchlist/groups/reorder",
                        "{\"ordered_ids\":[\"" + emoId + "\",\"" + emoId + "\"]}")
                .get("status").asInt()).isEqualTo(400);
        // 改名路径定位不存在分组 → 404
        assertThat(Api.call(port, alice, "PUT", "/api/watchlist/groups/999999", "{\"name\":\"幽灵\"}")
                .get("status").asInt()).isEqualTo(404);
    }

    @Test
    @Order(8)
    void deleteGroupCascadesMembershipAndClearGroupKeepsDefinition() throws Exception {
        JsonNode groups = Api.call(port, alice, "GET", "/api/watchlist/groups", null);
        String sciId = groups.at("/body/groups/1/id").asText();   // reorder 后 [emo, sci]

        // sci 组当前无成员（Order6 已互斥摘净）→ 先归入 600001.SH + 830001.BJ
        assertThat(entryOf(Api.call(port, alice, "PUT", "/api/watchlist/" + STREAK + "/group",
                "{\"group_id\":\"" + sciId + "\"}"), STREAK).at("/group_ids/0").asText()).isEqualTo(sciId);
        Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/members/" + MISSING, null);

        // 删组级联：定义移除 + 全员摘标签，标的实体保留
        JsonNode deleted = Api.call(port, alice, "DELETE", "/api/watchlist/groups/" + sciId, null);
        assertThat(deleted.get("status").asInt()).isEqualTo(200);
        assertThat(deleted.at("/body/groups").size()).isEqualTo(1);   // 只剩 emo
        assertThat(symbolOrder(deleted)).containsExactly(STREAK, MISSING, PLAIN_B, PLAIN_A);
        assertThat(entryOf(deleted, STREAK).at("/group_ids").size()).isZero();
        assertThat(entryOf(deleted, MISSING).at("/group_ids").size()).isZero();
        assertThat(Api.call(port, alice, "DELETE", "/api/watchlist/groups/999999", null)
                .get("status").asInt()).isEqualTo(404);

        // 清组：成员转未分组，分组定义保留
        JsonNode fresh = Api.call(port, alice, "POST", "/api/watchlist/groups",
                "{\"name\":\"观察\",\"color\":\"teal\"}");
        String watchId = fresh.at("/body/group/id").asText();
        Api.call(port, alice, "POST", "/api/watchlist/groups/" + watchId + "/members/" + MISSING, null);
        JsonNode cleared = Api.call(port, alice, "POST", "/api/watchlist/groups/" + watchId + "/clear", null);
        assertThat(cleared.get("status").asInt()).isEqualTo(200);
        assertThat(entryOf(cleared, MISSING).at("/group_ids").size()).isZero();
        assertThat(Api.call(port, alice, "GET", "/api/watchlist/groups", null).at("/body/groups").size())
                .isEqualTo(2);   // emo + 观察（定义保留）
    }

    @Test
    @Order(9)
    void perUserDataIsolation() throws Exception {
        // B 看不到 A 的任何数据
        JsonNode bobList = Api.call(port, bob, "GET", "/api/watchlist", null);
        assertThat(bobList.at("/body/symbols").size()).isZero();
        assertThat(Api.call(port, bob, "GET", "/api/watchlist/groups", null).at("/body/groups").size()).isZero();
        assertThat(Api.call(port, bob, "GET", "/api/watchlist/quotes", null).at("/body/quotes").size()).isZero();
        assertThat(Api.call(port, bob, "GET", "/api/watchlist/enriched", null).at("/body/rows").size()).isZero();

        // B 操作 A 的资源：跨用户路径定位一律 404 / 静默不触碰
        JsonNode groups = Api.call(port, alice, "GET", "/api/watchlist/groups", null);
        String aliceGroupId = groups.at("/body/groups/0/id").asText();
        assertThat(Api.call(port, bob, "PUT", "/api/watchlist/groups/" + aliceGroupId, "{\"name\":\"劫持\"}")
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, bob, "DELETE", "/api/watchlist/groups/" + aliceGroupId, null)
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, bob, "DELETE", "/api/watchlist/" + STREAK, null)
                .at("/body/symbols").size()).isZero();
        assertThat(Api.call(port, bob, "POST", "/api/watchlist/" + STREAK + "/top", null)
                .at("/body/symbols").size()).isZero();

        // A 的数据原封不动
        assertThat(Api.call(port, alice, "GET", "/api/watchlist", null).at("/body/symbols").size()).isEqualTo(4);
        assertThat(Api.call(port, alice, "GET", "/api/watchlist/groups", null).at("/body/groups").size()).isEqualTo(2);

        // 同一 symbol 各自持有互不干扰（per-user 行）
        assertThat(Api.call(port, bob, "POST", "/api/watchlist", "{\"symbol\":\"600001\",\"note\":\"b\"}")
                .at("/body/symbols").size()).isEqualTo(1);
        assertThat(Api.call(port, alice, "GET", "/api/watchlist", null).at("/body/symbols").size()).isEqualTo(4);
        assertThat(Api.call(port, bob, "DELETE", "/api/watchlist", null).at("/body/removed").asInt()).isEqualTo(1);
    }

    /**
     * 用户反馈 2026-09-13 契约反转：实时快照缺失的标的不再缺席——日线兜底行
     * （enriched 最新前复权收/前日收/涨跌，source=daily）。缓存空 → 全部自选走
     * 日线兜底（无 enriched 行的 MISSING 如实缺席）；缓存播种 → rt 行优先 +
     * 缺缓存行日线兜底（PLAIN_B）。
     */
    @Test
    @Order(10)
    void quotesFallBackToDailyWhenSnapshotMissing() throws Exception {
        // 缓存空 → 全部自选走日线兜底（MISSING 无 enriched 行如实缺席）
        snapshotCache.replaceAll(List.of());
        JsonNode empty = Api.call(port, alice, "GET", "/api/watchlist/quotes", null);
        assertThat(empty.get("status").asInt()).isEqualTo(200);
        assertThat(empty.at("/body/quotes").size()).isEqualTo(3);
        assertThat(empty.at("/body/quotes/0/source").asText()).isEqualTo("daily");
        assertThat(empty.at("/body/quotes/0/symbol").asText()).isEqualTo(STREAK);

        snapshotCache.replaceAll(List.of(
                // 播种序与自选序相反：证明输出按自选序而非缓存序
                new SnapshotQuote(PLAIN_A, null, 10.5, null, null, null, null, null, null,
                        null, null),
                new SnapshotQuote(STREAK, "贵州茅台", 1501.2, 1475.5, 1480.0, 1510.5, 1477.1,
                        51383.0, 7.68e9, 1.74, 1767576660000L),
                new SnapshotQuote("999999.SH", "非自选", 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0,
                        0.0, 1767576660000L)));

        JsonNode resp = Api.call(port, alice, "GET", "/api/watchlist/quotes", null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        JsonNode quotes = resp.at("/body/quotes");
        // 自选序：STREAK(rt) / MISSING(无缓存且无日线→缺席) / PLAIN_B(daily 兜底) / PLAIN_A(rt)
        assertThat(quotes.size()).isEqualTo(3);
        JsonNode first = quotes.get(0);
        assertThat(first.get("symbol").asText()).isEqualTo(STREAK);
        assertThat(first.get("price").asDouble()).isEqualTo(1501.2);
        assertThat(first.get("pct").asDouble()).isEqualTo(1.74);
        assertThat(first.get("close").asDouble()).isEqualTo(1475.5);
        assertThat(first.get("change_pct").asDouble()).isEqualTo(1.74);
        JsonNode second = quotes.get(1);
        assertThat(second.get("symbol").asText()).isEqualTo(PLAIN_B);
        assertThat(second.get("source").asText()).isEqualTo("daily");
        JsonNode third = quotes.get(2);
        assertThat(third.get("symbol").asText()).isEqualTo(PLAIN_A);
        // 缺源字段 null 不补零（ADR-0003）
        assertThat(third.get("price").asDouble()).isEqualTo(10.5);
        assertThat(third.get("pct").isNull()).isTrue();
        assertThat(third.get("close").isNull()).isTrue();
        assertThat(third.get("change_pct").isNull()).isTrue();
    }

    @Test
    @Order(11)
    void enrichedRowsExtGuardAndMissingSymbolNullRow() throws Exception {
        // 默认：自选序 = [600001.SH, 830001.BJ, 300001.SZ, 000001.SZ]（置顶后不变）
        JsonNode resp = Api.call(port, alice, "GET", "/api/watchlist/enriched", null);
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/as_of").asText()).isEqualTo(LAST.toString());
        assertThat(resp.at("/body/elapsed_ms").asLong()).isGreaterThanOrEqualTo(0);
        JsonNode rows = resp.at("/body/rows");
        assertThat(rows.size()).isEqualTo(4);

        JsonNode streakRow = rows.get(0);
        assertThat(streakRow.get("symbol").asText()).isEqualTo(STREAK);
        assertThat(streakRow.get("date").asText()).isEqualTo(LAST.toString());
        assertThat(streakRow.get("close").asDouble()).isCloseTo(12.1, within(1e-9));
        assertThat(streakRow.get("consecutive_limit_ups").asInt()).isEqualTo(2);
        assertThat(streakRow.has("ma5")).isTrue();          // screener 同源行形（M2 指标列）
        assertThat(streakRow.has("macd_dif")).isTrue();
        // 名称面（用户反馈 2026-09-13）：instruments 目录真名优先；测试环境目录空 →
        // 保持 symbol 兜底 null。注意本用例依赖 @Order 前置用例的 seedEnriched 播种，
        // 单方法直跑会因无数据行而出空行——须整类运行。
        assertThat(streakRow.get("name") == null
                || (streakRow.get("name").isTextual() && !streakRow.get("name").asText().isBlank()))
                .isTrue();

        // M54 涨跌停判定价列（上游 51be43e95 仅股票；与 M53 daily 同一 walk 单源）：
        // STREAK 末日 prevRef=11.0 → 涨停判定价 12.10−0.005、跌停 9.90+0.005；
        // walk 重算连板 = 落盘 streak（同源不漂移的活体证据）
        assertThat(streakRow.get("limit_up_price").asDouble())
                .isCloseTo(12.10 - 0.005, within(1e-9));
        assertThat(streakRow.get("limit_down_price").asDouble())
                .isCloseTo(9.90 + 0.005, within(1e-9));
        // PLAIN_B 创业板 20%：prev 15.25 → 18.30 → 18.295（板别口径正确性）
        JsonNode plainB = rows.get(2);
        assertThat(plainB.get("symbol").asText()).isEqualTo(PLAIN_B);
        assertThat(plainB.get("limit_up_price").asDouble())
                .isCloseTo(18.30 - 0.005, within(1e-9));
        // PLAIN_A 主板 10%：prev 8.10（序列 8.02..8.12）→ 8.91（整数分半进位）→ 8.905
        JsonNode plainA = rows.get(3);
        assertThat(plainA.get("symbol").asText()).isEqualTo(PLAIN_A);
        assertThat(plainA.get("limit_up_price").asDouble())
                .isCloseTo(8.91 - 0.005, within(1e-9));
        // 自选为主表：不在 enriched 的标的照出行、指标 null（前端渲染 —）
        JsonNode missingRow = rows.get(1);
        assertThat(missingRow.get("symbol").asText()).isEqualTo(MISSING);
        assertThat(missingRow.get("date").isNull()).isTrue();
        assertThat(missingRow.get("close").isNull()).isTrue();
        assertThat(missingRow.get("ma5").isNull()).isTrue();
        // stock 行判定价键恒在（LEFT JOIN null 行语义）：无行情 → null 保留
        assertThat(missingRow.get("limit_up_price").isNull()).isTrue();
        assertThat(missingRow.get("limit_down_price").isNull()).isTrue();

        // ext_columns 白名单：估值列放行（无观测 null）；未知列 fail-closed 400
        JsonNode valuation = Api.call(port, alice, "GET", "/api/watchlist/enriched?ext_columns=pe_ttm", null);
        assertThat(valuation.get("status").asInt()).isEqualTo(200);
        assertThat(valuation.at("/body/rows/0/pe_ttm").isNull()).isTrue();
        JsonNode unknown = Api.call(port, alice, "GET",
                "/api/watchlist/enriched?ext_columns=ma5,not_a_column", null);
        assertThat(unknown.get("status").asInt()).isEqualTo(400);
        assertThat(unknown.at("/body/errCode").asText()).isEqualTo("WATCHLIST-007");
    }

    @Test
    @Order(12)
    void clearAllReturnsRemovedCount() throws Exception {
        JsonNode cleared = Api.call(port, alice, "DELETE", "/api/watchlist", null);
        assertThat(cleared.get("status").asInt()).isEqualTo(200);
        assertThat(cleared.at("/body/removed").asInt()).isEqualTo(4);
        assertThat(Api.call(port, alice, "GET", "/api/watchlist", null).at("/body/symbols").size()).isZero();
        // 再清一次 → 0（幂等）
        assertThat(Api.call(port, alice, "DELETE", "/api/watchlist", null).at("/body/removed").asInt()).isZero();
        // 分组定义不受清空自选影响
        assertThat(Api.call(port, alice, "GET", "/api/watchlist/groups", null).at("/body/groups").size())
                .isEqualTo(2);
    }

    @Test
    @Order(13)
    void positionFlagToggleAndIsolation() throws Exception {
        // 自播种子（前置用例已清空）：两标的
        JsonNode seeded = Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"symbols\":[\"" + STREAK + "\",\"" + PLAIN_A + "\"],\"note\":\"\",\"group_id\":null,\"group_ids\":null}");
        assertThat(seeded.get("status").asInt()).isEqualTo(200);

        // 默认 false；标记后回读 true（契约键 position_flag）
        JsonNode entry0 = entryOf(Api.call(port, alice, "GET", "/api/watchlist", null), STREAK);
        assertThat(entry0.get("position_flag").isBoolean()).isTrue();
        assertThat(entry0.get("position_flag").asBoolean()).isFalse();

        JsonNode mark = Api.call(port, alice, "PUT", "/api/watchlist/" + STREAK + "/position",
                "{\"position\":true}");
        assertThat(mark.get("status").asInt()).isEqualTo(200);
        assertThat(entryOf(mark, STREAK).get("position_flag").asBoolean()).isTrue();
        assertThat(entryOf(mark, PLAIN_A).get("position_flag").asBoolean()).isFalse();

        // 取消标记 → false
        JsonNode unmark = Api.call(port, alice, "PUT", "/api/watchlist/" + STREAK + "/position",
                "{\"position\":false}");
        assertThat(entryOf(unmark, STREAK).get("position_flag").asBoolean()).isFalse();

        // 不存在标的 → 404（与 group 归属操作同口径）
        JsonNode ghost = Api.call(port, alice, "PUT", "/api/watchlist/999999.SH/position",
                "{\"position\":true}");
        assertThat(ghost.get("status").asInt()).isEqualTo(404);

        // B 用户不可见 A 的标记（条目级用户隔离）
        Api.call(port, bob, "POST", "/api/watchlist",
                "{\"symbol\":\"" + PLAIN_B + "\",\"note\":\"\",\"group_id\":null}");
        JsonNode bobMark = Api.call(port, bob, "PUT", "/api/watchlist/" + PLAIN_B + "/position",
                "{\"position\":true}");
        assertThat(entryOf(bobMark, PLAIN_B).get("position_flag").asBoolean()).isTrue();
        JsonNode aliceView = Api.call(port, alice, "GET", "/api/watchlist", null);
        assertThat(entryOf(aliceView, PLAIN_B)).isNull();
    }

    /**
     * 跨分组批量移动/复制（上游 api/watchlist.py {@code /groups/{id}/transfer} 回移）。
     *
     * <p>覆盖：copy 保来源标签、move 摘来源标签、ungrouped 来源只能 move、all 来源
     * 只能 copy、changed 计数（已在目标组内 → 0 幂等）、<b>全或无</b>（含过期选择
     * 整批拒绝不部分写入）、目标=来源 / 未知目标组 / 未知 action / 空选择 → 400。
     */
    @Test
    @Order(14)
    void groupTransferMoveCopyAndAllOrNothing() throws Exception {
        // 干净起点：清空后两只标的，PLAIN_A 在 sci、PLAIN_B 未分组
        Api.call(port, alice, "DELETE", "/api/watchlist", null);
        JsonNode seeded = Api.call(port, alice, "POST", "/api/watchlist/batch",
                "{\"symbols\":[\"" + PLAIN_A + "\",\"" + PLAIN_B + "\"],\"note\":\"\",\"group_id\":null,\"group_ids\":null}");
        assertThat(seeded.get("status").asInt()).isEqualTo(200);
        JsonNode groups = Api.call(port, alice, "GET", "/api/watchlist/groups", null);
        String sciId = groups.at("/body/groups/0/id").asText();
        String emoId = groups.at("/body/groups/1/id").asText();
        Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/members/" + PLAIN_A, null);

        // copy：来源标签保留，目标标签追加
        JsonNode copied = Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/transfer",
                "{\"target_group_id\":\"" + emoId + "\",\"symbols\":[\"" + PLAIN_A + "\"],\"action\":\"copy\"}");
        assertThat(copied.get("status").asInt()).isEqualTo(200);
        assertThat(copied.at("/body/changed").asInt()).isEqualTo(1);
        assertThat(entryOf(copied, PLAIN_A).at("/group_ids").size()).isEqualTo(2);

        // 幂等：已在目标组内 → changed=0（不重复追加）
        JsonNode again = Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/transfer",
                "{\"target_group_id\":\"" + emoId + "\",\"symbols\":[\"" + PLAIN_A + "\"],\"action\":\"copy\"}");
        assertThat(again.at("/body/changed").asInt()).isZero();
        assertThat(entryOf(again, PLAIN_A).at("/group_ids").size()).isEqualTo(2);

        // move：摘来源标签、保目标标签
        JsonNode moved = Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/transfer",
                "{\"target_group_id\":\"" + emoId + "\",\"symbols\":[\"" + PLAIN_A + "\"],\"action\":\"move\"}");
        assertThat(entryOf(moved, PLAIN_A).at("/group_ids").size()).isEqualTo(1);
        assertThat(entryOf(moved, PLAIN_A).at("/group_ids/0").asText()).isEqualTo(emoId);

        // 全或无：混入一只不属于来源分组的标的 → 整批拒绝，PLAIN_A 归属不变
        JsonNode rejected = Api.call(port, alice, "POST", "/api/watchlist/groups/" + emoId + "/transfer",
                "{\"target_group_id\":\"" + sciId + "\",\"symbols\":[\"" + PLAIN_A + "\",\"" + PLAIN_B + "\"],\"action\":\"move\"}");
        assertThat(rejected.get("status").asInt()).isEqualTo(400);
        assertThat(rejected.at("/body/errCode").asText()).isEqualTo("WATCHLIST-006");
        JsonNode unchanged = Api.call(port, alice, "GET", "/api/watchlist", null);
        assertThat(entryOf(unchanged, PLAIN_A).at("/group_ids/0").asText()).isEqualTo(emoId);
        assertThat(entryOf(unchanged, PLAIN_B).at("/group_ids").size()).isZero();

        // ungrouped 来源：只能 move（copy 拒绝）
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups/ungrouped/transfer",
                "{\"target_group_id\":\"" + sciId + "\",\"symbols\":[\"" + PLAIN_B + "\"],\"action\":\"copy\"}")
                .get("status").asInt()).isEqualTo(400);
        JsonNode fromUngrouped = Api.call(port, alice, "POST", "/api/watchlist/groups/ungrouped/transfer",
                "{\"target_group_id\":\"" + sciId + "\",\"symbols\":[\"" + PLAIN_B + "\"],\"action\":\"move\"}");
        assertThat(entryOf(fromUngrouped, PLAIN_B).at("/group_ids/0").asText()).isEqualTo(sciId);

        // all 来源：只能 copy（move 拒绝）
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups/all/transfer",
                "{\"target_group_id\":\"" + emoId + "\",\"symbols\":[\"" + PLAIN_A + "\"],\"action\":\"move\"}")
                .get("status").asInt()).isEqualTo(400);

        // 目标组=来源组 / 未知目标组 / 未知 action / 空选择 → 400
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/transfer",
                "{\"target_group_id\":\"" + sciId + "\",\"symbols\":[\"" + PLAIN_B + "\"],\"action\":\"move\"}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/transfer",
                "{\"target_group_id\":\"999999\",\"symbols\":[\"" + PLAIN_B + "\"],\"action\":\"move\"}")
                .at("/body/errCode").asText()).isEqualTo("WATCHLIST-006");
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/transfer",
                "{\"target_group_id\":\"" + emoId + "\",\"symbols\":[\"" + PLAIN_B + "\"],\"action\":\"bogus\"}")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/groups/" + sciId + "/transfer",
                "{\"target_group_id\":\"" + emoId + "\",\"symbols\":[],\"action\":\"move\"}")
                .get("status").asInt()).isEqualTo(400);
    }

    /**
     * 候选导入（上游 {@code /import-codes}）：**识别不出不报错、只标 matched:false**。
     *
     * <p>候选清单的语义是「用户粘贴一段代码，个别错的留在清单里让用户看见」，
     * 整批 400 会让人没法用。真写入要等用户确认后走 {@code /batch}。
     *
     * <p>另锁 ocr-status 恒不可用（前端据此隐藏截图入口）与 csv/image 的如实拒绝。
     */
    @Test
    @Order(15)
    void importCodesReturnsCandidatesNotWrites() throws Exception {
        Api.call(port, alice, "DELETE", "/api/watchlist", null);

        JsonNode result = Api.call(port, alice, "POST", "/api/watchlist/import-codes",
                "{\"text\":\"" + PLAIN_A + " 600000.SH NOT_A_CODE\"}");
        assertThat(result.get("status").asInt()).isEqualTo(200);
        assertThat(result.at("/body/candidates").size()).isEqualTo(3);
        assertThat(result.at("/body/unmatched_count").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(result.at("/body/provider").asText()).isNotBlank();

        // 关键：导入**不自动写自选**
        assertThat(Api.call(port, alice, "GET", "/api/watchlist", null)
                .at("/body/symbols").size()).as("候选导入不得直接写入自选").isEqualTo(0);

        // 空文本 → 400
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/import-codes", "{\"text\":\"  \"}")
                .get("status").asInt()).isEqualTo(400);

        // OCR 未接入：如实报不可用（前端隐藏入口），上传面同样语义拒绝
        var ocr = Api.call(port, alice, "GET", "/api/watchlist/ocr-status").get("body");
        assertThat(ocr.get("available").asBoolean()).isFalse();
        assertThat(ocr.get("provider").asText()).isEqualTo("none");
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/import-image", null)
                .get("status").asInt()).isEqualTo(400);
        // import-csv 已真做（multipart 消费面）——JSON POST 不再 400 拒面而是 415
        // （Unsupported Media Type；真流在 RejectSurfaceLiftFlowTest multipart 面覆盖）
        assertThat(Api.call(port, alice, "POST", "/api/watchlist/import-csv", null)
                .get("status").asInt()).isEqualTo(415);
    }
}
