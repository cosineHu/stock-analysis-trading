package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 策略池 v2（TSP v0.3.35 api/strategy_pool.py 回移）HTTP 端到端：
 *
 * <p>池成员（纯顺序语义、重复拒绝、only_if_empty 迁移上载、expected_revision
 * 乐观锁）/ 策略库元数据（归档可逆——归档移出池、归档禁入池、恢复不自动回池、
 * discard 清记录）/ 分组定义（重名 400、删组摘标签）/ GET 惰性登记 added_at /
 * /api/strategies 附带 library 字段（archived 过滤 + group_name 解析消费点）/
 * 用户隔离（池状态 per-user）。错误面：ValueError→400、KeyError→404 同上游。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StrategyPoolApiFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("strategy-pool-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
        registry.add("app.data.fuyao.base-url", () -> "http://127.0.0.1:1");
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

    HttpClient client;
    HttpClient alice;
    String firstStrategyId;
    String secondStrategyId;

    @BeforeAll
    void loginAndPickStrategies() throws Exception {
        client = Api.loginClient(port, "poolbob");
        alice = Api.loginClient(port, "poolalice");
        JsonNode catalog = Api.call(port, client, "GET", "/api/strategies", null);
        assertThat(catalog.at("/body/strategies").size()).isPositive();
        firstStrategyId = catalog.at("/body/strategies/0/id").asText();
        secondStrategyId = catalog.at("/body/strategies/1/id").asText();
    }

    /** 空池起步 + GET 惰性登记：策略目录 id 补 added_at（revision 前进）。 */
    @Test
    @Order(1)
    void emptySnapshotLazilyRegistersStrategies() throws Exception {
        JsonNode snapshot = Api.call(port, client, "GET", "/api/strategy-pool", null);
        assertThat(snapshot.get("status").asInt()).isEqualTo(200);
        assertThat(snapshot.at("/body/groups").size()).isZero();
        assertThat(snapshot.at("/body/pool").size()).isZero();
        // 惰性登记：目录策略全部有 meta（added_at 非空——加入时间排序立即生效）
        assertThat(snapshot.at("/body/meta").size()).isPositive();
        assertThat(snapshot.at("/body/meta/" + firstStrategyId + "/added_at").isNull())
                .isFalse();
        assertThat(snapshot.at("/body/meta/" + firstStrategyId + "/archived").asBoolean())
                .isFalse();
        long revision = snapshot.at("/body/revision").asLong();
        // 二次 GET 幂等：已登记不动，revision 不漂移
        JsonNode again = Api.call(port, client, "GET", "/api/strategy-pool", null);
        assertThat(again.at("/body/revision").asLong()).isEqualTo(revision);
    }

    /** 池成员：整体替换（顺序即池顺序）、重复拒绝、only_if_empty、乐观锁。 */
    @Test
    @Order(2)
    void poolEntriesReplaceOrderDedupeAndOptimisticLock() throws Exception {
        JsonNode put = Api.call(port, client, "PUT", "/api/strategy-pool/entries",
                "{\"pool\":[\"" + secondStrategyId + "\",\"" + firstStrategyId + "\"]}");
        assertThat(put.get("status").asInt()).isEqualTo(200);
        assertThat(put.at("/body/pool/0").asText()).isEqualTo(secondStrategyId);
        assertThat(put.at("/body/pool/1").asText()).isEqualTo(firstStrategyId);
        long revision = put.at("/body/revision").asLong();

        // 重复 ID 拒绝
        assertThat(Api.call(port, client, "PUT", "/api/strategy-pool/entries",
                "{\"pool\":[\"" + firstStrategyId + "\",\"" + firstStrategyId + "\"]}")
                .get("status").asInt()).isEqualTo(400);

        // 乐观锁：expected_revision 不匹配 → 400
        assertThat(Api.call(port, client, "PUT", "/api/strategy-pool/entries",
                "{\"pool\":[],\"expected_revision\":" + (revision + 5) + "}")
                .get("status").asInt()).isEqualTo(400);
        // 乐观锁：匹配 → 成功
        assertThat(Api.call(port, client, "PUT", "/api/strategy-pool/entries",
                "{\"pool\":[\"" + firstStrategyId + "\"],\"expected_revision\":" + revision + "}")
                .at("/body/pool/0").asText()).isEqualTo(firstStrategyId);

        // only_if_empty：池非空 → 静默保留（迁移上载语义）
        JsonNode keep = Api.call(port, client, "PUT", "/api/strategy-pool/entries",
                "{\"pool\":[\"" + secondStrategyId + "\"],\"only_if_empty\":true}");
        assertThat(keep.at("/body/pool/0").asText()).isEqualTo(firstStrategyId);
        assertThat(keep.at("/body/pool").size()).isEqualTo(1);

        // add 幂等 / remove 404
        JsonNode added = Api.call(port, client, "POST",
                "/api/strategy-pool/entries/" + secondStrategyId, null);
        assertThat(added.at("/body/pool").size()).isEqualTo(2);
        JsonNode idem = Api.call(port, client, "POST",
                "/api/strategy-pool/entries/" + secondStrategyId, null);
        assertThat(idem.at("/body/pool").size()).isEqualTo(2);
        assertThat(Api.call(port, client, "DELETE",
                "/api/strategy-pool/entries/ghost_strategy", null)
                .get("status").asInt()).isEqualTo(404);
    }

    /** 归档族：归档移出池 + 禁入池；恢复不自动回池；discard 清记录。 */
    @Test
    @Order(3)
    void archiveSemantics() throws Exception {
        // 收敛池到两只
        Api.call(port, client, "PUT", "/api/strategy-pool/entries",
                "{\"pool\":[\"" + firstStrategyId + "\",\"" + secondStrategyId + "\"]}");

        // 归档：移出池 + meta 标记 + archived_at 落时间
        JsonNode archived = Api.call(port, client, "POST",
                "/api/strategy-pool/strategies/" + secondStrategyId + "/archive", null);
        assertThat(archived.get("status").asInt()).isEqualTo(200);
        assertThat(archived.at("/body/pool").size()).isEqualTo(1);
        assertThat(archived.at("/body/pool/0").asText()).isEqualTo(firstStrategyId);
        assertThat(archived.at("/body/meta/" + secondStrategyId + "/archived").asBoolean())
                .isTrue();
        assertThat(archived.at("/body/meta/" + secondStrategyId + "/archived_at").isNull())
                .isFalse();

        // 归档禁入池（PUT 与 add 双路）
        assertThat(Api.call(port, client, "PUT", "/api/strategy-pool/entries",
                "{\"pool\":[\"" + secondStrategyId + "\"]}").get("status").asInt())
                .isEqualTo(400);
        assertThat(Api.call(port, client, "POST",
                "/api/strategy-pool/entries/" + secondStrategyId, null)
                .get("status").asInt()).isEqualTo(400);

        // 恢复：回库不回池
        JsonNode restored = Api.call(port, client, "POST",
                "/api/strategy-pool/strategies/" + secondStrategyId + "/unarchive", null);
        assertThat(restored.at("/body/meta/" + secondStrategyId + "/archived").asBoolean())
                .isFalse();
        assertThat(restored.at("/body/meta/" + secondStrategyId + "/archived_at").isNull())
                .isTrue();
        assertThat(restored.at("/body/pool").size()).isEqualTo(1);

        // 未归档恢复 → 404；无记录 discard → 404
        assertThat(Api.call(port, client, "POST",
                "/api/strategy-pool/strategies/" + secondStrategyId + "/unarchive", null)
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, client, "DELETE",
                "/api/strategy-pool/strategies/ghost_strategy/record", null)
                .get("status").asInt()).isEqualTo(404);

        // discard：清库级记录并摘池
        JsonNode discarded = Api.call(port, client, "DELETE",
                "/api/strategy-pool/strategies/" + firstStrategyId + "/record", null);
        assertThat(discarded.get("status").asInt()).isEqualTo(200);
        assertThat(discarded.at("/body/meta").has(firstStrategyId)).isFalse();
        assertThat(discarded.at("/body/pool").size()).isZero();
    }

    /** 分组定义：建/重名 400/挂策略/重命名/重排/删除摘标签。 */
    @Test
    @Order(4)
    void groupLifecycle() throws Exception {
        JsonNode created = Api.call(port, client, "POST", "/api/strategy-pool/groups",
                "{\"name\":\"核心池\"}");
        assertThat(created.get("status").asInt()).isEqualTo(200);
        String coreId = created.at("/body/group/id").asText();
        assertThat(created.at("/body/group/name").asText()).isEqualTo("核心池");

        // 重名（casefold）拒绝；空名/超长拒绝
        assertThat(Api.call(port, client, "POST", "/api/strategy-pool/groups",
                "{\"name\":\"核心池\"}").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/strategy-pool/groups",
                "{\"name\":\"\"}").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/strategy-pool/groups",
                "{\"name\":\"" + "x".repeat(25) + "\"}").get("status").asInt())
                .isEqualTo(400);

        JsonNode second = Api.call(port, client, "POST", "/api/strategy-pool/groups",
                "{\"name\":\"观察池\"}");
        String watchId = second.at("/body/group/id").asText();

        // 挂策略分组；未知分组 400
        JsonNode grouped = Api.call(port, client, "POST",
                "/api/strategy-pool/strategies/" + firstStrategyId + "/group",
                "{\"group\":\"" + coreId + "\"}");
        assertThat(grouped.at("/body/meta/" + firstStrategyId + "/group").asText())
                .isEqualTo(coreId);
        assertThat(Api.call(port, client, "POST",
                "/api/strategy-pool/strategies/" + firstStrategyId + "/group",
                "{\"group\":\"nope\"}").get("status").asInt()).isEqualTo(400);

        // 重排（数组顺序即展示顺序）；集合不一致 400
        JsonNode reordered = Api.call(port, client, "PUT", "/api/strategy-pool/groups/reorder",
                "{\"ordered_ids\":[\"" + watchId + "\",\"" + coreId + "\"]}");
        assertThat(reordered.at("/body/groups/0/id").asText()).isEqualTo(watchId);
        assertThat(Api.call(port, client, "PUT", "/api/strategy-pool/groups/reorder",
                "{\"ordered_ids\":[\"" + coreId + "\"]}").get("status").asInt())
                .isEqualTo(400);

        // 重命名：其他组重名 400；未知组 404
        assertThat(Api.call(port, client, "PUT", "/api/strategy-pool/groups/" + watchId,
                "{\"name\":\"核心池\"}").get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "PUT", "/api/strategy-pool/groups/ghost",
                "{\"name\":\"任何\"}").get("status").asInt()).isEqualTo(404);

        // 删组：组内策略转未分组（仅摘标签）；未知组 404
        JsonNode deleted = Api.call(port, client, "DELETE",
                "/api/strategy-pool/groups/" + coreId, null);
        assertThat(deleted.get("status").asInt()).isEqualTo(200);
        assertThat(deleted.at("/body/meta/" + firstStrategyId + "/group").isNull()).isTrue();
        assertThat(Api.call(port, client, "DELETE", "/api/strategy-pool/groups/ghost", null)
                .get("status").asInt()).isEqualTo(404);
    }

    /** /api/strategies 列表与详情附带 library 字段（archived/分组名/加入时间）。 */
    @Test
    @Order(5)
    void strategiesCarryLibraryField() throws Exception {
        // 归档一只 + 另一只挂分组
        JsonNode created = Api.call(port, client, "POST", "/api/strategy-pool/groups",
                "{\"name\":\"库分组\"}");
        String groupId = created.at("/body/group/id").asText();
        Api.call(port, client, "POST",
                "/api/strategy-pool/strategies/" + firstStrategyId + "/group",
                "{\"group\":\"" + groupId + "\"}");
        Api.call(port, client, "POST",
                "/api/strategy-pool/strategies/" + secondStrategyId + "/archive", null);

        JsonNode catalog = Api.call(port, client, "GET", "/api/strategies", null);
        JsonNode firstLibrary = null;
        JsonNode secondLibrary = null;
        for (JsonNode s : catalog.at("/body/strategies")) {
            if (firstStrategyId.equals(s.path("id").asText())) {
                firstLibrary = s.path("library");
            }
            if (secondStrategyId.equals(s.path("id").asText())) {
                secondLibrary = s.path("library");
            }
        }
        assertThat(firstLibrary).as("列表 library 字段在位").isNotNull();
        assertThat(firstLibrary.path("group").asText()).isEqualTo(groupId);
        assertThat(firstLibrary.path("group_name").asText()).isEqualTo("库分组");
        assertThat(firstLibrary.path("archived").asBoolean()).isFalse();
        assertThat(firstLibrary.path("added_at").isNull()).isFalse();
        assertThat(secondLibrary.path("archived").asBoolean()).isTrue();

        // 详情同形
        JsonNode detail = Api.call(port, client, "GET",
                "/api/strategies/" + firstStrategyId, null);
        assertThat(detail.at("/body/library/group_name").asText()).isEqualTo("库分组");
    }

    /** 池状态 per-user 隔离：alice 的池独立于 bob。 */
    @Test
    @Order(6)
    void userIsolation() throws Exception {
        JsonNode bobSnapshot = Api.call(port, client, "GET", "/api/strategy-pool", null);
        JsonNode aliceSnapshot = Api.call(port, alice, "GET", "/api/strategy-pool", null);
        assertThat(aliceSnapshot.at("/body/pool").size()).isZero();
        assertThat(aliceSnapshot.at("/body/meta").size())
                .as("alice 惰性登记自己的 meta，与 bob 池无关")
                .isNotEqualTo(bobSnapshot.at("/body/pool").size());

        // alice 写自己的池不影响 bob
        Api.call(port, alice, "PUT", "/api/strategy-pool/entries",
                "{\"pool\":[\"" + firstStrategyId + "\"]}");
        JsonNode bobAfter = Api.call(port, client, "GET", "/api/strategy-pool", null);
        assertThat(bobAfter.at("/body/revision").asLong())
                .isEqualTo(bobSnapshot.at("/body/revision").asLong());
    }

    /** 未登录 401。 */
    @Test
    @Order(7)
    void unauthenticatedRejected() throws Exception {
        assertThat(Api.call(port, Api.newClient(), "GET", "/api/strategy-pool", null)
                .get("status").asInt()).isEqualTo(401);
    }
}
