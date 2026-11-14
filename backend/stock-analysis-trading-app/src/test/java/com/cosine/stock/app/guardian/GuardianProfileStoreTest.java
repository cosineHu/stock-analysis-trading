package com.cosine.stock.app.guardian;

import com.cosine.stock.infrastructure.config.DataProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link GuardianProfileStore} 档案语义锚（上游 guardian_store.py 对偶）：
 * create_baseline 幂等、状态机白名单与 status_since 变化才刷、checks 滚动
 * 52、trailing-only 标定、路径逃逸拒绝、combinations 截 10 与损坏读 null。
 */
class GuardianProfileStoreTest {

    @TempDir
    Path dir;

    private GuardianProfileStore store() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new GuardianProfileStore(props);
    }

    private Map<String, Object> baseline(String kind) {
        Map<String, Object> baseline = new LinkedHashMap<>();
        baseline.put("kind", kind);
        baseline.put("objective", "sharpe");
        return baseline;
    }

    @Test
    void createBaselineIsIdempotentAndStartsPending() {
        GuardianProfileStore s = store();
        Map<String, Object> first = s.createBaseline("ma_golden_cross", "trailing_reference",
                "sharpe", "2026-11-12", new LinkedHashMap<>(), Map.of("origin_run_id", "r1"));
        assertThat(first.get("status")).isEqualTo("pending");
        assertThat(first.get("schema_version")).isEqualTo(1);
        // 二次入护：返回现有档案（不覆盖历史），metrics 原样保留
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("score", 1.5);
        s.setBaselineMetrics("ma_golden_cross", metrics);
        Map<String, Object> second = s.createBaseline("ma_golden_cross", "mining_gate",
                "sharpe", "2026-11-12", Map.of("score", 9.9), Map.of());
        assertThat(second).containsKey("checks");
        assertThat(second.get("created_at")).isEqualTo(first.get("created_at"));
        assertThat(((Map<?, ?>) second.get("baseline")).get("kind")).isEqualTo("trailing_reference");
    }

    @Test
    void rejectsUnknownBaselineKindAndInvalidStrategyId() {
        GuardianProfileStore s = store();
        assertThatThrownBy(() -> s.createBaseline("x", "no_such_kind", "sharpe", "2026-11-12",
                Map.of(), Map.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.createBaseline("../escape", "trailing_reference",
                "sharpe", "2026-11-12", Map.of(), Map.of())).isInstanceOf(IllegalArgumentException.class);
        // 路径逃逸：id 合法形态但 resolve 越界被拦（.. 形态同时被正则拒绝）
        assertThat(dir.resolve("user_data").resolve("strategy_guardian")).doesNotExist();
    }

    @Test
    void statusMachineValidatesAndBumpsStatusSinceOnlyOnChange() throws Exception {
        GuardianProfileStore s = store();
        s.createBaseline("s1", "trailing_reference", "sharpe", "2026-11-12", Map.of(), Map.of());
        Map<?, ?> afterCreate = s.find("s1").orElseThrow();
        String sinceAtCreate = String.valueOf(afterCreate.get("status_since"));
        Thread.sleep(5);
        // pending → healthy：变化刷 status_since
        s.setStatus("s1", "healthy", null);
        Map<?, ?> afterHealthy = s.find("s1").orElseThrow();
        assertThat(afterHealthy.get("status")).isEqualTo("healthy");
        assertThat(String.valueOf(afterHealthy.get("status_since"))).isNotEqualTo(sinceAtCreate);
        // healthy → healthy（同状态带 reason）：status_since 不动，updated_at 动
        Thread.sleep(5);
        String sinceBefore = String.valueOf(s.find("s1").orElseThrow().get("status_since"));
        s.setStatus("s1", "healthy", "定期复验维持");
        Map<?, ?> afterSame = s.find("s1").orElseThrow();
        assertThat(afterSame.get("status_since")).isEqualTo(sinceBefore);
        assertThat(String.valueOf(afterSame.get("updated_at")))
                .isNotEqualTo(String.valueOf(afterHealthy.get("updated_at")));
        // 非法状态拒绝；retired 合法（不自动复验的承载态）
        assertThatThrownBy(() -> s.setStatus("s1", "frobnicated", null))
                .isInstanceOf(IllegalArgumentException.class);
        s.setStatus("s1", "retired", "复验退化超退役阈值");
    }

    @Test
    void checksRollToMax52() {
        GuardianProfileStore s = store();
        s.createBaseline("s2", "trailing_reference", "sharpe", "2026-11-12", Map.of(), Map.of());
        for (int i = 0; i < 60; i++) {
            Map<String, Object> check = new LinkedHashMap<>();
            check.put("checked_at", "2026-01-%02dT00:00:00Z".formatted((i % 28) + 1));
            check.put("verdict", "healthy");
            check.put("seq", i);
            s.appendCheck("s2", check);
        }
        List<?> checks = (List<?>) s.find("s2").orElseThrow().get("checks");
        assertThat(checks).hasSize(GuardianProfileStore.MAX_CHECKS);
        // 滚动是丢最老：最后一条 seq=59 仍在，seq=0 已滚出
        assertThat(((Map<?, ?>) checks.get(checks.size() - 1)).get("seq")).isEqualTo(59);
        assertThat(((Map<?, ?>) checks.get(0)).get("seq")).isEqualTo(60 - GuardianProfileStore.MAX_CHECKS);
    }

    @Test
    void baselineMetricsOnlyForTrailing() {
        GuardianProfileStore s = store();
        s.createBaseline("mg", "mining_gate", "sharpe", "2026-11-12",
                Map.of("score", 1.2), Map.of("origin_run_id", "r9"));
        // mining_gate 基线不可标定回填（metrics 在 create 时已带）
        assertThatThrownBy(() -> s.setBaselineMetrics("mg", Map.of("score", 3.0)))
                .isInstanceOf(IllegalArgumentException.class);
        s.createBaseline("tr", "trailing_reference", "sharpe", "2026-11-12", Map.of(), Map.of());
        s.setBaselineMetrics("tr", Map.of("score", 0.8, "n_trades", 40));
        Map<?, ?> baseline = (Map<?, ?>) s.find("tr").orElseThrow().get("baseline");
        Map<?, ?> metrics = (Map<?, ?>) baseline.get("metrics");
        assertThat(metrics.get("score")).isEqualTo(0.8);
        assertThat(metrics.get("calibrated_at")).isNotNull();
    }

    @Test
    void dropRemovesProfileOnlyAndListSortsAscending() throws Exception {
        GuardianProfileStore s = store();
        s.createBaseline("b_list", "trailing_reference", "sharpe", "2026-11-12", Map.of(), Map.of());
        Thread.sleep(5);
        s.createBaseline("a_list", "trailing_reference", "sharpe", "2026-11-12", Map.of(), Map.of());
        List<Map<String, Object>> profiles = s.listProfiles();
        // updated_at 升序（上游 list_profiles 契约）
        assertThat(profiles.stream().map(p -> p.get("strategy_id"))).containsExactly("b_list", "a_list");
        assertThat(s.drop("b_list")).isTrue();
        assertThat(s.find("b_list")).isEmpty();
        // drop 不碰策略源码面（只删本目录档案）
        assertThat(s.drop("nope_missing")).isFalse();
    }

    @Test
    void combinationsRoundTripTruncatesAndCorruptReadsNull() throws Exception {
        GuardianProfileStore s = store();
        assertThat(s.readCombinations()).isNull();
        List<Object> suggestions = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Map<String, Object> sug = new LinkedHashMap<>();
            sug.put("a", "s" + i);
            sug.put("b", "t" + i);
            sug.put("corr", 0.1 * i);
            suggestions.add(sug);
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("schema_version", 1);
        doc.put("generated_at", "2026-11-12T00:00:00Z");
        doc.put("window_start", "2026-05-01");
        doc.put("window_end", "2026-11-12");
        doc.put("pairs_evaluated", 66);
        doc.put("suggestions", suggestions);
        s.writeCombinations(doc);
        Map<String, Object> read = s.readCombinations();
        assertThat(read).isNotNull();
        assertThat((List<?>) read.get("suggestions")).hasSize(GuardianProfileStore.MAX_SUGGESTIONS);
        // 损坏 → null（fail-closed 降级，不抛）
        Path combos = dir.resolve("user_data").resolve("strategy_guardian")
                .resolve(GuardianProfileStore.COMBINATIONS_FILE);
        Files.writeString(combos, "{not json");
        assertThat(s.readCombinations()).isNull();
    }
}
