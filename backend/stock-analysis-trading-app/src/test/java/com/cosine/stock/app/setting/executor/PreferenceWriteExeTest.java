package com.cosine.stock.app.setting.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.setting.UserConfigValueRepository;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 偏好写开关（上游 {@code settings.py} 46 个 PUT 对偶）。
 *
 * <p>核心纪律有两条，都在这里锁住：
 * <ol>
 *   <li><b>能落库的必须真读回</b>——写进去的值下次 GET 能叠回默认值之上，
 *       否则用户看到「保存成功」但开关没变；</li>
 *   <li><b>不能生效的必须拒绝并说明</b>——落库一个「分钟同步已开启」而调度根本
 *       不存在，是说了做不到。</li>
 * </ol>
 */
final class PreferenceWriteExeTest {

    /** 内存版存储：只实现本用例用到的两个方法，其余按空实现。 */
    private static final class FakeValues extends UserConfigValueRepository {
        final Map<Long, Map<String, String>> store = new HashMap<>();

        FakeValues() {
            super(null);
        }

        @Override
        public Optional<String> findValue(long userId, String configKey) {
            return Optional.ofNullable(store.getOrDefault(userId, Map.of()).get(configKey));
        }

        @Override
        public void upsert(long userId, String configKey, String rawValue) {
            store.computeIfAbsent(userId, k -> new HashMap<>()).put(configKey, rawValue);
        }
    }

    private FakeValues values;
    private PreferenceWriteExe exe;

    @BeforeEach
    void setUp() {
        values = new FakeValues();
        // 免起 SecurityContext：直接固定当前用户
        UserContextResolver stub = new UserContextResolver(null) {
            @Override
            public long currentUserId() {
                return 42L;
            }
        };
        exe = new PreferenceWriteExe(values, stub, new AuctionWindowPrefExe(null, "09:15", "09:30"));
    }

    // ── 落库类 ──────────────────────────────────────────────────────────

    @Test
    void storesNavOrderAndReadsItBack() {
        var response = exe.write("nav-order", Map.of("nav_order", List.of("/a", "/b")));
        assertThat(response).containsEntry("nav_order", List.of("/a", "/b"));
        // 关键：真读得回来（GET /preferences 靠 stored() 叠加）
        assertThat(exe.stored(42L)).containsEntry("nav_order", List.of("/a", "/b"));
    }

    @Test
    void dashboardLayoutAcceptsNullToResetToDefault() {
        exe.write("dashboard-layout", Map.of("layout", Map.of("v", 1, "items", List.of())));
        assertThat(exe.stored(42L)).containsEntry("dashboard_layout", Map.of("v", 1, "items", List.of()));

        // null = 恢复默认布局（前端 saveDashboardLayout(null)），必须能存 null 而不是报错
        var reset = exe.write("dashboard-layout", Collections.singletonMap("layout", null));
        assertThat(reset).containsEntry("dashboard_layout", null);
    }

    @Test
    void columnListStoresUnderColumnsKey() {
        var cols = List.of(Map.of("id", "code", "visible", true));
        var response = exe.write("watchlist-columns", Map.of("columns", cols));
        // 响应形状是 {columns: [...]}（前端 updateWatchlistColumns 的 request<T> 同形）
        assertThat(response).containsEntry("columns", cols);
        assertThat(exe.read(42L, "watchlist_columns")).isPresent();
    }

    @Test
    void assistantMaskStoresEnabledFlag() {
        var response = exe.write("assistant-mask", Map.of("enabled", false));
        assertThat(response).containsEntry("assistant_mask_enabled", false);
        assertThat(exe.stored(42L)).containsEntry("assistant_mask_enabled", false);
    }

    @Test
    void realtimeQuotesAddsContractModeField() {
        // 前端该端点返回 {realtime_quotes_enabled, realtime_allowed?, mode?, error?}
        var response = exe.write("realtime-quotes", Map.of("realtime_quotes_enabled", true));
        assertThat(response).containsEntry("realtime_quotes_enabled", true).containsKey("mode");
    }

    @Test
    void monitorWritesOnlySubmittedKeys() {
        // 前端整屏一个 save，但只提交改动过的子集
        var response = exe.write("realtime-monitor", Map.of(
                "screener_auto_run", true,
                "minute_intraday_refresh_interval", 6));
        assertThat(response).containsEntry("screener_auto_run", true)
                .containsEntry("minute_intraday_refresh_interval", 6);
        assertThat(exe.stored(42L))
                .as("未提交的键不得被写成 null")
                .doesNotContainKey("strategy_monitor_ids");
    }

    @Test
    void monitorRejectsEmptyBody() {
        assertThatThrownBy(() -> exe.write("realtime-monitor", Map.of()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("至少要提交一项");
    }

    // ── 拒绝类 ──────────────────────────────────────────────────────────

    @Test
    void unsupportedPreferenceIsRejectedWithReasonNot404() {
        // 分钟同步调度本部署没有：落库会让用户看到「已开启」而什么都不发生
        assertThatThrownBy(() -> exe.write("minute-sync", Map.of("minute_sync_enabled", true)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("分钟同步")
                .extracting(e -> ((BizException) e).getErrCode())
                .isEqualTo("PREF-501");
    }

    @Test
    void unsupportedNeverTouchesStorage() {
        assertThatThrownBy(() -> exe.write("pipeline-schedule", Map.of("hour", 15, "minute", 30)))
                .isInstanceOf(BizException.class);
        assertThat(values.store).as("拒绝路径绝不留半截写入").isEmpty();
    }

    @Test
    void assistantAutoApproveIsRejectedBecauseGateIsAlwaysOn() {
        // 前端把它渲染成「已开启: 不经确认直接写入」，本仓闸门恒开 → 落库即假话
        assertThatThrownBy(() -> exe.write("assistant-auto-approve", Map.of("enabled", true)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("确认闸门");
    }

    @Test
    void webhookPreferencesPointAtRealChannelSurface() {
        assertThatThrownBy(() -> exe.write("feishu-webhook", Map.of("url", "https://x.example.com")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("/api/notify/channels");
    }

    @Test
    void unknownSlugIsRejectedNotSilentlyIgnored() {
        assertThatThrownBy(() -> exe.write("no-such-preference", Map.of()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("未知偏好项");
    }

    // ── 形状校验（fail-closed）──────────────────────────────────────────

    @Test
    void wrongTypeIsRejectedWithFieldName() {
        assertThatThrownBy(() -> exe.write("assistant-mask", Map.of("enabled", "yes")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("布尔");
    }

    @Test
    void missingFieldIsRejected() {
        assertThatThrownBy(() -> exe.write("nav-order", Map.of()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须是数组");
    }

    @Test
    void unsupportedBeatsShapeValidation() {
        // 拒绝类不校验形状：直接给「不支持」，比先抱怨字段缺更贴近用户诉求
        assertThatThrownBy(() -> exe.write("email-smtp", Map.of()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("通知渠道");
    }

    // ── nav-layout（v0.3.36 导航分类）──────────────────────────────────

    private static Map<String, Object> page(String id) {
        return Map.of("type", "page", "id", id);
    }

    private static Map<String, Object> group(String id, String label, List<Map<String, Object>> children) {
        return Map.of("type", "group", "id", id, "label", label, "children", children);
    }

    @Test
    @SuppressWarnings("unchecked")
    void navLayoutStoresLayoutAndDerivesFlatNavOrder() {
        var layout = Map.<String, Object>of("v", 1, "items", List.of(
                page("/watchlist"),
                group("group:a", "研究", List.of(page("/factors"), page("/backtest")))));
        var response = exe.write("nav-layout", Map.of("nav_layout", layout));
        // 响应三键齐全（前端 saveNavLayout 的 request<T> 同形）
        assertThat(response).containsKeys("nav_layout", "nav_order", "nav_hidden");
        // 看板固定前置（清洗后的布局第一位），平铺顺序随之含「/」
        assertThat((List<String>) response.get("nav_order"))
                .containsExactly("/", "/watchlist", "/factors", "/backtest");
        // 清洗后的布局真落库（页面节点重建为规范形 + 看板前置）
        var cleaned = (Map<String, Object>) exe.stored(42L).get("nav_layout");
        assertThat((List<?>) cleaned.get("items")).hasSize(3);
        assertThat(((Map<String, Object>) ((List<?>) cleaned.get("items")).get(1)).get("id"))
                .isEqualTo("/watchlist");
    }

    @Test
    @SuppressWarnings("unchecked")
    void navLayoutForcesDashboardAtTopAndCleansShape() {
        var layout = Map.<String, Object>of("v", 1, "items", List.of(
                group("group:g", "  报表  ", List.of(page("/data")))));
        var response = exe.write("nav-layout", Map.of("nav_layout", layout));
        var cleaned = (Map<String, Object>) response.get("nav_layout");
        var items = (List<Map<String, Object>>) cleaned.get("items");
        // 看板固定顶层第一位；label 去空格（上游 validate_nav_layout 同口径）
        assertThat(items.get(0)).isEqualTo(Map.of("type", "page", "id", "/"));
        assertThat(items.get(1).get("label")).isEqualTo("报表");
    }

    @Test
    @SuppressWarnings("unchecked")
    void navLayoutNullResetsGroupsButKeepsLegacyOrder() {
        exe.write("nav-order", Map.of("nav_order", List.of("/watchlist", "/factors")));
        // null = 解散分类回平铺；此时不改 nav_order（上游 set_nav_layout 同语义）
        var response = exe.write("nav-layout",
                Collections.singletonMap("nav_layout", null));
        assertThat(response).containsEntry("nav_layout", null);
        assertThat((List<String>) response.get("nav_order"))
                .containsExactly("/watchlist", "/factors");
    }

    @Test
    void navLayoutWritesHiddenAtomically() {
        var response = exe.write("nav-layout", Map.of(
                "nav_layout", Map.of("v", 1, "items", List.of(page("/watchlist"))),
                "nav_hidden", List.of("/regime", "/regime", "/")));
        // 去重 + 看板不可隐藏（上游 dict.fromkeys(x for x in hidden if x != "/")）
        assertThat(response).containsEntry("nav_hidden", List.of("/regime"));
        assertThat(exe.stored(42L)).containsEntry("nav_hidden", List.of("/regime"));
    }

    @Test
    void navLayoutRejectsNestedGroupsAndBadShapes() {
        // 分类里塞分类
        var nested = Map.<String, Object>of("v", 1, "items", List.of(
                group("group:a", "A", List.of(
                        group("group:b", "B", List.of())))));
        assertThatThrownBy(() -> exe.write("nav-layout", Map.of("nav_layout", nested)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("嵌套");
        // 非法分类 id
        var badGroup = Map.<String, Object>of("v", 1, "items", List.of(group("evil", "A", List.of())));
        assertThatThrownBy(() -> exe.write("nav-layout", Map.of("nav_layout", badGroup)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("分类 ID");
        // 重复页面
        var duplicated = Map.<String, Object>of("v", 1, "items", List.of(page("/factors"), page("/factors")));
        assertThatThrownBy(() -> exe.write("nav-layout", Map.of("nav_layout", duplicated)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只能出现一次");
        // 错误版本
        var wrongVersion = Map.<String, Object>of("v", 2, "items", List.of());
        assertThatThrownBy(() -> exe.write("nav-layout", Map.of("nav_layout", wrongVersion)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("版本");
        // 看板移入分类
        var dashboardInGroup = Map.<String, Object>of("v", 1, "items",
                List.of(group("group:a", "A", List.of(page("/")))));
        assertThatThrownBy(() -> exe.write("nav-layout", Map.of("nav_layout", dashboardInGroup)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("看板");
        // 校验失败不留半截写入
        assertThat(values.store).isEmpty();
    }

    @Test
    void navLayoutRefusesOverwriteOfHigherVersion() {
        // 盘上已是 v2（更高版本创建）：拒绝覆盖而不是把用户布局降级
        values.upsert(42L, PreferenceWriteExe.KEY_PREFIX + "nav_layout",
                "{\"v\":2,\"items\":[]}");
        var fresh = Map.<String, Object>of("v", 1, "items", List.of());
        assertThatThrownBy(() -> exe.write("nav-layout", Map.of("nav_layout", fresh)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("更高版本");
    }

    // ── ui-prefs（v0.3.36 界面偏好权威副本）────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void uiPrefsMergeWhitelistedScalarsOnly() {
        var response = exe.write("ui-prefs", Map.of(
                "theme", "dark",
                "page_zoom", 1.25,
                "assistant_fab_enabled", false,
                "evil_key", Map.of("x", 1)));   // 白名单外：忽略，不是报错
        var saved = (Map<String, Object>) response.get("ui_prefs");
        assertThat(saved)
                .containsEntry("theme", "dark")
                .containsEntry("page_zoom", 1.25)
                .containsEntry("assistant_fab_enabled", false)
                .doesNotContainKey("evil_key");
        // GET /preferences 叠加时 ui_prefs 整块在位
        assertThat(exe.stored(42L)).containsKey("ui_prefs");
    }

    @Test
    @SuppressWarnings("unchecked")
    void uiPrefsNullDeletesKeyBackToFrontendDefault() {
        exe.write("ui-prefs", Map.of("theme", "dark"));
        var response = exe.write("ui-prefs",
                Collections.singletonMap("theme", null));
        assertThat((Map<String, Object>) response.get("ui_prefs")).doesNotContainKey("theme");
    }

    @Test
    void uiPrefsGuardrails() {
        // theme 只收 light/dark
        assertThatThrownBy(() -> exe.write("ui-prefs", Map.of("theme", "purple")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("light / dark");
        // 非标量拒绝
        assertThatThrownBy(() -> exe.write("ui-prefs", Map.of("nav_groups", List.of("a"))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只接受标量");
        // strategy_pool 须为 ID 列表的 JSON 文本
        assertThatThrownBy(() -> exe.write("ui-prefs", Map.of("strategy_pool", "not-json")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("策略 ID 列表");
        assertThatThrownBy(() -> exe.write("ui-prefs", Map.of("strategy_pool", "[1,2]")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("策略 ID 列表");
        // 合法 JSON 文本放行
        assertThat(exe.write("ui-prefs", Map.of("strategy_pool", "[\"st_a\",\"st_b\"]"))
                ).isNotNull();
    }

    @Test
    void uiPrefsBlobIsSizeCapped() {
        var big = "x".repeat(PreferenceWriteExe.UI_PREFS_MAX_BYTES);
        assertThatThrownBy(() -> exe.write("ui-prefs", Map.of("nav_state", big)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("16KB");
    }

    @Test
    void strategyPoolShadowMergesIntoUiPrefsWithoutClobbering() {
        exe.write("ui-prefs", Map.of("theme", "dark"));
        exe.shadowStrategyPool(List.of("st_a", "st_b"));
        @SuppressWarnings("unchecked")
        var blob = (Map<String, Object>) exe.stored(42L).get("ui_prefs");
        assertThat(blob).containsEntry("theme", "dark");
        assertThat((String) blob.get("strategy_pool")).isEqualTo("[\"st_a\",\"st_b\"]");
    }

    // ── 存储隔离 ────────────────────────────────────────────────────────

    @Test
    void storedIsIsolatedPerUser() {
        exe.write("nav-order", Map.of("nav_order", List.of("/x")));
        assertThat(exe.stored(42L)).containsKey("nav_order");
        assertThat(exe.stored(99L)).as("别的用户不该看到他人偏好").isEmpty();
    }

    @Test
    void corruptStoredValueDegradesToUnset() {
        values.upsert(42L, PreferenceWriteExe.KEY_PREFIX + "nav_order", "not-json");
        // 一条读不出来的偏好不该让整个设置页打不开
        assertThat(exe.stored(42L)).doesNotContainKey("nav_order");
    }
}
