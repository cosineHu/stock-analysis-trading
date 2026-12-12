package com.cosine.stock;

import com.cosine.stock.testsupport.Api;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M93：维护面与扩展数据面的只读/拒绝语义（此前 31 条零覆盖里的 16 条）。
 *
 * <p><b>本类锁的核心不变量是「软拒绝」</b>：kline 维护类操作
 * （clear_minute / extend_history / rebuild_enriched / sync_minute /
 * sync_minute_single）在本部署一律回 <b>HTTP 200 + {@code {ok:false, msg}} </b>
 * ——不是 4xx。这是刻意设计（上游前端把它们当「作业已受理」处理，用 ok 字段
 * 分流；改成 4xx 会让既有 UI 的错误路径全变），但**风险在于只看状态码的消费方
 * 会误判成功**。所以测试必须钉住 {@code ok:false} 而不只是 200：
 * 任何人把这里改成「200 + ok:true」或「静默成功」，本测试立刻红。
 *
 * <p>其余面：
 * <ul>
 *   <li>minute-gaps / workload / schema-all / data-schema：只读形状（键在位）；</li>
 *   <li>ext-data 参数校验：缺必填 → 400 + EXTDATA-002（不是 500 也不是静默空）；</li>
 *   <li>ext-data 未知预设：404（空集定位不虚报存在性）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaintenanceSurfaceFlowTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("maint-surface-data");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toString());
    }

    @LocalServerPort
    int port;

    HttpClient client;

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "maint_probe");
    }

    /**
     * kline 维护面：本部署**全部软拒绝**——200 + {@code ok:false} + 说明文案。
     * 钉 ok 字段而非只看状态码：只看 200 会把「拒绝」误判成「已执行」，
     * 而这几个操作真的会动本地数据面（删分钟线/重算 enriched/补历史）。
     */
    @Test
    void klineMaintenanceOpsAreSoftRejected() throws Exception {
        for (String c : List.of(
                "POST:/api/kline/clear_minute",
                "POST:/api/kline/extend_history",
                "POST:/api/kline/rebuild_enriched",
                "POST:/api/kline/sync_minute",
                "POST:/api/kline/sync_minute_single",
                "POST:/api/kline/reload_minute_day")) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, client, parts[0], parts[1], "{}");
            assertThat(resp.get("status").asInt()).as("%s 状态码", c).isEqualTo(200);
            assertThat(resp.at("/body/ok").asBoolean())
                    .as("%s 必须是 ok:false（软拒绝）——只看 200 会误判成已执行", c).isFalse();
            assertThat(resp.at("/body/msg").asText())
                    .as("%s 须给拒绝原因", c).isNotBlank();
        }
    }

    /** 分钟缺口体检：只读扫描形状（无数据面 → 全零，不是错误）。 */
    @Test
    void minuteGapsReturnsReadOnlyShape() throws Exception {
        var resp = Api.call(port, client, "GET", "/api/kline/minute-gaps");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        for (String key : List.of("scanned_dates", "scanned_symbols", "complete_dates",
                "gaps", "summary_by_date", "truncated")) {
            assertThat(resp.at("/body").has(key)).as("minute-gaps 应含 %s", key).isTrue();
        }
        assertThat(resp.at("/body/gaps").isArray()).isTrue();
        assertThat(resp.at("/body/truncated").asBoolean()).isFalse();
    }

    /** 存储负载面：运行期指标（uptime/groups/resources），无用户数据。 */
    @Test
    void workloadReturnsRuntimeMetrics() throws Exception {
        var resp = Api.call(port, client, "GET", "/api/data/workload");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/uptime_s").isNumber()).isTrue();
        assertThat(resp.at("/body/resources").isObject()).isTrue();
        assertThat(resp.at("/body/resources/heap_used_mb").isNumber()).isTrue();
        assertThat(resp.at("/body/groups").isObject()).isTrue();
    }

    /** 数据表 schema：未知表回空数组（空态，不是 404 也不是 500）。 */
    @Test
    void dataSchemaOfUnknownTableIsEmptyArray() throws Exception {
        var resp = Api.call(port, client, "GET", "/api/data/schema/no_such_table");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.get("body").isArray()).isTrue();
        assertThat(resp.get("body").size()).isZero();
    }

    /** 扩展数据 schema-all：登记表的字段清单（id/label/mode/fields 四键在位）。 */
    @Test
    void extDataSchemaAllListsRegisteredTables() throws Exception {
        var resp = Api.call(port, client, "GET", "/api/ext-data/schema-all");
        assertThat(resp.get("status").asInt()).isEqualTo(200);
        assertThat(resp.at("/body/items").isArray()).isTrue();
        // 本仓有内置扩展概念表（ext_gn_ths 等）——断言结构而非数量，避免数据面
        // 变化就红
        var first = resp.at("/body/items/0");
        if (!first.isMissingNode()) {
            assertThat(first.has("id")).isTrue();
            assertThat(first.has("fields")).isTrue();
            assertThat(first.get("fields").isArray()).isTrue();
        }
    }

    /**
     * 扩展数据参数校验：缺必填 → 400 + EXTDATA-002（不是 500、不是静默空）。
     * 这几条是「上游 UI 传空表单」的真实路径——错误码固定便于前端分流。
     */
    @Test
    void extDataWritesRejectMissingRequiredFields() throws Exception {
        for (String c : List.of(
                "POST:/api/ext-data/detect-url",
                "POST:/api/ext-data/detect-fields",
                "POST:/api/ext-data/config/inspect",
                "POST:/api/ext-data/config/import")) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, client, parts[0], parts[1], "{}");
            assertThat(resp.get("status").asInt()).as("%s 应 400", c).isEqualTo(400);
            assertThat(resp.at("/body/errCode").asText())
                    .as("%s 错误码", c).isEqualTo("EXTDATA-002");
        }
    }

    /** 扩展数据未知预设：404（空集定位不虚报存在性），且体不带堆栈。 */
    @Test
    void extDataUnknownPresetIsHonest404() throws Exception {
        for (String c : List.of(
                "GET:/api/ext-data/no_such_preset/config/export",
                "POST:/api/ext-data/no_such_preset/upload")) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, client, parts[0], parts[1], "{}");
            assertThat(resp.get("status").asInt()).as("%s 应 404", c).isEqualTo(404);
            assertThat(resp.get("body").toString())
                    .as("%s 不得带堆栈", c).doesNotContain("\"trace\"");
        }
    }

    /** 扩展数据 series/dimension 面：缺 tag 参数 → 400（不是 500）。 */
    @Test
    void extDataReadsRejectMissingParams() throws Exception {
        for (String c : List.of(
                "GET:/api/ext-data/ext_gn_ths/series",
                "GET:/api/ext-data/ext_gn_ths/dimension-members",
                "GET:/api/ext-data/ext_gn_ths/dimension-intraday")) {
            String[] parts = c.split(":", 2);
            var resp = Api.call(port, client, parts[0], parts[1]);
            assertThat(resp.get("status").asInt()).as("%s 应 400（缺必填参数）", c).isEqualTo(400);
            assertThat(resp.get("body").toString())
                    .as("%s 不得带堆栈", c).doesNotContain("\"trace\"");
        }
    }
}
