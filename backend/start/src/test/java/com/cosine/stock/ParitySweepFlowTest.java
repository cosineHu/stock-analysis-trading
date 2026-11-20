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
 * parity 清扫全面断言：此前 404 的 GET 挂载面端点全部转为诚实响应（非 404、
 * 形状齐全）；点击类 POST 转为语义化拒绝/幂等 ok（不再裸 404）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Testcontainers
class ParitySweepFlowTest {

    static final Path dataDir = createTempDir();

    static Path createTempDir() {
        try {
            return Files.createTempDirectory("parity-s1");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.data.dir", () -> dataDir.toAbsolutePath().toString());
        registry.add("app.pipeline.enabled", () -> "false");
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

    @BeforeAll
    void login() throws Exception {
        client = Api.loginClient(port, "aparity");
    }

    /** 挂载期 GET：零 404 且顶层形状键在位。 */
    @Test
    void allMountedGetsAreHonest() throws Exception {
        List<String[]> cases = List.of(
                new String[]{"/api/financials/status", "available"},
                new String[]{"/api/financials/reports", "reports"},
                new String[]{"/api/market-recap/reports", "reports"},
                new String[]{"/api/stock-analysis/reports", "reports"},
                new String[]{"/api/regime/coverage", "rows"},
                new String[]{"/api/custom-signals", "signals"},
                new String[]{"/api/custom-signals/options", "fields"},
                new String[]{"/api/settings/capability-matrix", "capabilities"},
                new String[]{"/api/settings/ai", "ai_provider"},
                new String[]{"/api/settings/endpoints", "endpoints"},
                new String[]{"/api/ext-data/schema-all", "items"},
                new String[]{"/api/ext-data", "items"},
                new String[]{"/api/analysis-menus", "items"},
                new String[]{"/api/settings/data-sources", "builtin"});
        for (String[] c : cases) {
            var resp = Api.call(port, client, "GET", c[0]);
            assertThat(resp.get("status").asInt())
                    .as("GET %s 应非 404", c[0]).isNotEqualTo(404);
            assertThat(resp.get("status").asInt())
                    .as("GET %s 应 200", c[0]).isEqualTo(200);
            assertThat(resp.get("body").has(c[1]))
                    .as("GET %s 应含键 %s", c[0], c[1]).isTrue();
        }
    }

    @Test
    void capabilityMatrixHonestProjection() throws Exception {
        var body = Api.call(port, client, "GET", "/api/settings/capability-matrix").get("body");
        assertThat(body.get("tickflow_tier").asText()).isEqualTo("none");
        var caps = body.get("capabilities");
        assertThat(caps.size()).isEqualTo(7);
        // 无 FUYAO_API_KEY 的测试上下文：全部 usable=false（诚实）
        int usable = 0;
        for (var c : caps) {
            if (c.get("usable").asBoolean()) {
                usable++;
            }
        }
        assertThat(usable).isEqualTo(0);
    }

    @Test
    void regimeCoverageZerosWithoutData() throws Exception {
        var body = Api.call(port, client, "GET", "/api/regime/coverage").get("body");
        assertThat(body.get("rows").asInt()).isEqualTo(0);
        assertThat(body.get("earliest_date").isNull()).isTrue();
    }

    /** 点击类操作：破坏性维护→语义拒绝；幂等操作→ok；未知预设/策略构建→语义 4xx。 */
    @Test
    void clickOpsSemantic() throws Exception {
        assertThat(Api.call(port, client, "POST", "/api/data/clear").get("body").get("ok").asBoolean())
                .isFalse();
        assertThat(Api.call(port, client, "POST", "/api/kline/repair_daily")
                .get("body").get("ok").asBoolean()).isFalse();
        assertThat(Api.call(port, client, "POST", "/api/data/refresh-cache")
                .get("body").get("ok").asBoolean()).isTrue();
        assertThat(Api.call(port, client, "POST", "/api/capabilities/redetect")
                .get("body").get("ok").asBoolean()).isTrue();
        assertThat(Api.call(port, client, "POST", "/api/index/sync_instruments")
                .get("body").get("ok").asBoolean()).isTrue();
        assertThat(Api.call(port, client, "POST", "/api/settings/data-sources/reload")
                .get("body").get("ok").asBoolean()).isTrue();
        assertThat(Api.call(port, client, "POST", "/api/ext-data/presets/nope/fetch")
                .get("status").asInt()).isEqualTo(404);
        assertThat(Api.call(port, client, "POST", "/api/strategies/code/validate")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/custom-signals/ai/generate")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/regime/mainline/recompute")
                .get("status").asInt()).isEqualTo(400);
        assertThat(Api.call(port, client, "POST", "/api/settings/ai")
                .get("status").asInt()).isEqualTo(400);
    }

    /**
     * AI 草稿连通性测试（上游 {@code probe_ai_config} 对偶）：<b>不保存任何配置</b>，
     * 失败也走 200 + {@code ok=false}（前端内联展示在测试徽章）。
     *
     * <p>关键断言是 {@code applied=false + note}——本仓 AI 由 .env 驱动、界面覆写 400，
     * 缺这句用户会以为「点测试成功 = 配置改好了」。另锁「不带 key 时不触网」：
     * 缺参必须在校验层短路，不能真发请求出去。
     */
    @Test
    void aiSettingsProbeIsHonestAndDoesNotPersist() throws Exception {
        var before = Api.call(port, client, "GET", "/api/settings/ai").get("body");

        var noKey = Api.call(port, client, "POST", "/api/settings/ai/test",
                "{\"base_url\":\"https://api.example.invalid\",\"model\":\"gpt-4o\"}");
        assertThat(noKey.get("status").asInt()).as("失败仍 200（前端内联展示）").isEqualTo(200);
        assertThat(noKey.at("/body/ok").asBoolean()).isFalse();
        assertThat(noKey.at("/body/error_type").asText()).isNotBlank();
        assertThat(noKey.at("/body/applied").asBoolean()).as("界面覆写不生效").isFalse();
        assertThat(noKey.at("/body/note").asText()).contains(".env").contains("不会生效");

        // 带 key + 不可达地址 → 网络失败也走 ok=false，且不抛 500
        var unreachable = Api.call(port, client, "POST", "/api/settings/ai/test",
                "{\"api_key\":\"sk-not-real\",\"base_url\":\"https://127.0.0.1:1\",\"model\":\"gpt-4o\"}");
        assertThat(unreachable.get("status").asInt()).isEqualTo(200);
        assertThat(unreachable.at("/body/ok").asBoolean()).isFalse();
        assertThat(unreachable.at("/body/error").asText()).isNotBlank();
        assertThat(unreachable.at("/body/error").asText())
                .as("api_key 绝不出现在错误里").doesNotContain("sk-not-real");

        // 探测不落库：GET /settings/ai 在探测前后一致
        var after = Api.call(port, client, "GET", "/api/settings/ai").get("body");
        assertThat(after.get("ai_model")).isEqualTo(before.get("ai_model"));
        assertThat(after.get("has_ai_key")).isEqualTo(before.get("has_ai_key"));
        assertThat(after.get("ai_configured")).isEqualTo(before.get("ai_configured"));
    }

    /**
     * 信号归档往返（TSP v0.3.35 回移，api/signals.py _set_archived 对偶）：
     * 保存 → 归档（archived=true + archived_at 落时间）→ 列表携带 → 恢复
     * （archived=false + archived_at 清空）→ 未知 id 404。
     */
    @Test
    void customSignalArchiveRoundTrip() throws Exception {
        // 保存一个最小信号（契约体透传，id 必填）
        var saved = Api.call(port, client, "POST", "/api/custom-signals", """
                {"id":"sig_arch_probe","name":"归档探针","kind":"price","rules":[]}
                """);
        assertThat(saved.get("status").asInt()).isEqualTo(200);

        // 归档：signal 回显 archived=true + archived_at 非空
        var archived = Api.call(port, client, "POST",
                "/api/custom-signals/sig_arch_probe/archive", null);
        assertThat(archived.get("status").asInt()).isEqualTo(200);
        assertThat(archived.at("/body/ok").asBoolean()).isTrue();
        assertThat(archived.at("/body/signal/archived").asBoolean()).isTrue();
        assertThat(archived.at("/body/signal/archived_at").isNull()).isFalse();

        // 列表携带归档位
        boolean listedArchived = false;
        for (var s : Api.call(port, client, "GET", "/api/custom-signals", null)
                .at("/body/signals")) {
            if ("sig_arch_probe".equals(s.path("id").asText())) {
                listedArchived = s.path("archived").asBoolean();
            }
        }
        assertThat(listedArchived).isTrue();

        // 恢复：archived=false + archived_at=null
        var restored = Api.call(port, client, "POST",
                "/api/custom-signals/sig_arch_probe/unarchive", null);
        assertThat(restored.at("/body/signal/archived").asBoolean()).isFalse();
        assertThat(restored.at("/body/signal/archived_at").isNull()).isTrue();

        // 未知 id → 404（上游 HTTPException(404) 同语义）
        assertThat(Api.call(port, client, "POST", "/api/custom-signals/sig_ghost/archive", null)
                .get("status").asInt()).isEqualTo(404);
    }

    /**
     * M33：DELETE /{id}（移动端 SignalsPage 删除入口）——删后列表即不可见；
     * 幂等（deleteIfExists：未知 id 再删仍 ok，与 archive 的 404 口径不同，
     * 如实断言不抹平）；id 字符集白名单外（路径穿越形态）→ 400 SIGNAL-ID-001。
     */
    @Test
    void customSignalDeleteRemovesFromListAndIsIdempotent() throws Exception {
        var saved = Api.call(port, client, "POST", "/api/custom-signals", """
                {"id":"sig_del_probe","name":"删除探针","kind":"price","rules":[]}
                """);
        assertThat(saved.get("status").asInt()).isEqualTo(200);

        var deleted = Api.call(port, client, "DELETE", "/api/custom-signals/sig_del_probe", null);
        assertThat(deleted.get("status").asInt()).isEqualTo(200);
        assertThat(deleted.at("/body/ok").asBoolean()).isTrue();

        // 删后列表即不可见
        boolean stillListed = false;
        for (var s : Api.call(port, client, "GET", "/api/custom-signals", null)
                .at("/body/signals")) {
            if ("sig_del_probe".equals(s.path("id").asText())) {
                stillListed = true;
            }
        }
        assertThat(stillListed).isFalse();

        // 幂等：未知 id 再删仍 ok（deleteIfExists 语义；与 archive 404 口径并存）
        assertThat(Api.call(port, client, "DELETE", "/api/custom-signals/sig_del_probe", null)
                .at("/body/ok").asBoolean()).isTrue();

        // 字符集白名单外 → 400 SIGNAL-ID-001 fail-closed
        var invalid = Api.call(port, client, "DELETE", "/api/custom-signals/bad..id", null);
        assertThat(invalid.get("status").asInt()).isEqualTo(400);
        assertThat(invalid.at("/body/errCode").asText()).isEqualTo("SIGNAL-ID-001");
    }

    /**
     * 信号保存的 created_at / archived 治理（上游 {@code save_signal} 逐条对偶）：
     * 纯透传会让两件事出错——(a) 编辑旧载荷不带 archived 时把归档信号静默「复活」
     * （{@code AddFactorSignalDialog} 固定 id {@code f_{factor}} 做 upsert，最容易踩）；
     * (b) 新建不写 created_at，列表按 created_at 倒序会把新信号沉到最后。
     */
    @Test
    void customSignalSaveGovernsCreatedAtAndArchived() throws Exception {
        // 1) 新建：服务端补写 created_at（前端 emptySignal 不带该字段）
        var created = Api.call(port, client, "POST", "/api/custom-signals", """
                {"id":"sig_gov","name":"治理探针","kind":"entry","enabled":true,
                 "conditions":[{"left":"close","op":">","right":"10"}]}
                """);
        assertThat(created.get("status").asInt()).isEqualTo(200);
        String createdAt = created.at("/body/signal/created_at").asText();
        assertThat(createdAt).as("新建必须补写 created_at").isNotBlank();
        assertThat(createdAt)
                .as("本地时区秒精度、无时区后缀（前端裸字符串切片展示）")
                .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}");
        assertThat(created.at("/body/signal/archived").asBoolean()).isFalse();
        assertThat(created.at("/body/signal/archived_at").isNull()).as("未归档时期为 null").isTrue();

        // 2) 归档
        assertThat(Api.call(port, client, "POST", "/api/custom-signals/sig_gov/archive", null)
                .get("status").asInt()).isEqualTo(200);

        // 3) 关键：不带 archived 的编辑保存不得复活归档（上游「未携带 → 保留盘上原值」）
        var edited = Api.call(port, client, "POST", "/api/custom-signals", """
                {"id":"sig_gov","name":"治理探针改名","kind":"entry","enabled":true,
                 "conditions":[{"left":"close","op":">","right":"11"}]}
                """);
        assertThat(edited.at("/body/signal/archived").asBoolean())
                .as("载荷未携带 archived → 保留盘上 true，不得静默复活").isTrue();
        assertThat(edited.at("/body/signal/archived_at").isTextual())
                .as("归档时间不得被清空").isTrue();

        // 4) created_at 不漂移：编辑沿用盘上原值
        assertThat(edited.at("/body/signal/created_at").asText())
                .as("编辑不得刷新创建时间").isEqualTo(createdAt);

        // 5) 显式携带 archived=false 才恢复（且清 archived_at）
        var restored = Api.call(port, client, "POST", "/api/custom-signals", """
                {"id":"sig_gov","name":"治理探针改名","kind":"entry","enabled":true,
                 "archived":false,"conditions":[{"left":"close","op":">","right":"11"}]}
                """);
        assertThat(restored.at("/body/signal/archived").asBoolean()).isFalse();
        assertThat(restored.at("/body/signal/archived_at").isNull()).isTrue();

        // 6) 列表可见且带 created_at（排序键存在）
        boolean listed = false;
        for (var s : Api.call(port, client, "GET", "/api/custom-signals", null).at("/body/signals")) {
            if ("sig_gov".equals(s.path("id").asText())) {
                listed = true;
                assertThat(s.path("created_at").asText()).isEqualTo(createdAt);
                assertThat(s.path("archived").asBoolean()).isFalse();
            }
        }
        assertThat(listed).isTrue();
    }

    /**
     * 偏好写开关（上游 {@code settings.py} 46 个 PUT 的对偶）：<b>能真生效的落库并读回，
     * 不能生效的拒绝并说明原因</b>。
     *
     * <p>这条测试锁两件事：
     * <ol>
     *   <li>落库的键写进去后 {@code GET /api/settings/preferences} 能读回来——不叠这一层，
     *       前端会「保存成功但开关没变」；</li>
     *   <li>分钟同步那类需要本仓不存在的后端调度才能生效的键，必须 400 + 具体原因，
     *       <b>不能</b>无声落库（会让用户以为已开启）。</li>
     * </ol>
     */
    @Test
    void preferenceWritesPersistWhatCanActuallyTakeEffect() throws Exception {
        // 1) 导航顺序：落库 → GET 读回同样的值
        var written = Api.call(port, client, "PUT", "/api/settings/preferences/nav-order",
                "{\"nav_order\":[\"/watchlist\",\"/screener\"]}");
        assertThat(written.get("status").asInt()).isEqualTo(200);
        assertThat(written.at("/body/nav_order").toString()).contains("/watchlist");
        var prefs = Api.call(port, client, "GET", "/api/settings/preferences").get("body");
        assertThat(prefs.get("nav_order").toString()).as("写入的偏好必须在 GET 里读回")
                .contains("/screener");

        // 2) 看板布局：对象透传 + null 恢复默认
        var layout = Api.call(port, client, "PUT", "/api/settings/preferences/dashboard-layout",
                "{\"layout\":{\"v\":1,\"items\":[]}}");
        assertThat(layout.at("/body/dashboard_layout/v").asInt()).isEqualTo(1);
        var reset = Api.call(port, client, "PUT", "/api/settings/preferences/dashboard-layout",
                "{\"layout\":null}");
        assertThat(reset.get("body").get("dashboard_layout").isNull()).as("null = 恢复默认布局").isTrue();

        // 2.5) 单键 GET 必须合并 stored 覆盖层（M11 实测踩中：PUT 成功但单键 GET
        // 只回默认值 = 「保存成功但没生效」的假失败观感）
        assertThat(Api.call(port, client, "PUT", "/api/settings/preferences/watchlist-groups-in-nav",
                "{\"watchlist_groups_in_nav\":true}").get("status").asInt()).isEqualTo(200);
        var single = Api.call(port, client, "GET", "/api/settings/preferences/watchlist_groups_in_nav");
        assertThat(single.get("status").asInt()).isEqualTo(200);
        assertThat(single.at("/body/watchlist_groups_in_nav").asBoolean())
                .as("单键 GET 读回写入值而非默认 false").isTrue();

        // 3) 列配置：GET 形状 {columns}，未写入时不伪造空数组
        var cols = Api.call(port, client, "GET", "/api/settings/preferences/watchlist-columns");
        assertThat(cols.get("status").asInt()).isEqualTo(200);
        assertThat(cols.get("body").has("columns")).isTrue();

        // 4) 不能生效的键：400 + 原因，且不落库
        var sync = Api.call(port, client, "PUT", "/api/settings/preferences/minute-sync",
                "{\"minute_sync_enabled\":true}");
        assertThat(sync.get("status").asInt()).as("如实拒绝而非 404").isEqualTo(400);
        assertThat(sync.at("/body/message").asText()).contains("分钟同步");
        var afterSync = Api.call(port, client, "GET", "/api/settings/preferences").get("body");
        assertThat(afterSync.get("minute_sync_enabled").asBoolean())
                .as("拒绝路径绝不能留下半截写入").isFalse();

        // 5) 助手免确认：闸门恒开，落库即假话 → 拒绝
        assertThat(Api.call(port, client, "PUT",
                "/api/settings/preferences/assistant-auto-approve", "{\"enabled\":true}")
                .get("status").asInt()).isEqualTo(400);

        // 6) 手动触发类 POST 也不得裸 404
        assertThat(Api.call(port, client, "POST",
                "/api/settings/preferences/limit-ladder-monitor/run").get("status").asInt())
                .isEqualTo(400);
        // webhook-test 已真做（渠道面复用）：永远 200 {ok, detail}——无渠道 → 诚实未配置
        var webhookTest = Api.call(port, client, "POST",
                "/api/settings/preferences/webhook-test", "{\"channel\":\"feishu\"}");
        assertThat(webhookTest.get("status").asInt()).isEqualTo(200);
        assertThat(webhookTest.at("/body/ok").asBoolean()).isFalse();
        assertThat(webhookTest.at("/body/detail").asText()).contains("尚未配置");
    }

    /** change-password 真实链：错旧密码拒绝、对新密码改密成功。 */
    @Test
    void changePasswordRealFlow() throws Exception {
        // 新用户：注册默认密码 secret123 → 错旧密码 400 → 正确旧密码改密 ok → 新密码可登录
        Api.call(port, Api.newClient(), "POST", "/api/auth/register",
                "{\"username\":\"apw\",\"password\":\"secret123\"}");
        var wrong = Api.call(port, client, "POST", "/api/auth/change-password",
                "{\"username\":\"apw\",\"old_password\":\"wrong\",\"new_password\":\"NewPass456!\"}");
        assertThat(wrong.get("status").asInt()).isEqualTo(400);

        var own = Api.loginClient(port, "apw");
        var ok = Api.call(port, own, "POST", "/api/auth/change-password",
                "{\"old_password\":\"secret123\",\"new_password\":\"NewPass456!\"}");
        assertThat(ok.get("body").get("ok").asBoolean()).isTrue();

        var relogin = Api.call(port, Api.newClient(), "POST", "/api/auth/login",
                "{\"username\":\"apw\",\"password\":\"NewPass456!\"}");
        assertThat(relogin.get("status").asInt()).isEqualTo(200);
    }
}
