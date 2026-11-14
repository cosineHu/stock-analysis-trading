package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.config.DataProperties;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 守护组合创建执行体（票08）：建议对 fail-closed（不在最新扫描建议 → 拒）、
 * enriched 日历锚缺失 → 拒、幂等（同对重创建 created=false + 基线补齐）、
 * 叶子校验（嵌套 composite 拒 / 子策略不存在拒）、50 上限、
 * {@link CompositeStrategyStore} JSON 往返与损坏档跳过。
 */
class GuardianCombinationExeTest {

    @TempDir
    Path tempDir;

    // ── 夹具 ──

    private DataProperties dataProps() {
        DataProperties props = new DataProperties();
        props.setDir(tempDir.toAbsolutePath().toString());
        return props;
    }

    private GuardianCombinationExe exe() {
        return new GuardianCombinationExe(new GuardianProfileStore(dataProps()),
                new CompositeStrategyStore(dataProps()),
                StrategyRegistry.withBuiltinDefaults(),
                new GuardianRunExe(null, null, dataProps()));
    }

    private void seedSuggestions(String a, String b) throws Exception {
        Path root = tempDir.resolve("user_data").resolve("strategy_guardian");
        Files.createDirectories(root);
        String doc = "{\"schema_version\":1,\"generated_at\":\"" + Instant.now() + "\","
                + "\"window_start\":\"2026-01-05\",\"window_end\":\"2026-03-01\","
                + "\"pairs_evaluated\":1,\"suggestions\":[{\"a\":\"" + a + "\",\"b\":\"" + b
                + "\",\"corr\":-0.42,\"common_days\":126}]}";
        Files.writeString(root.resolve("combinations.json"), doc, StandardCharsets.UTF_8);
    }

    private void seedEnrichedAnchor() throws Exception {
        Files.createDirectories(tempDir.resolve("kline_daily_enriched").resolve("date=2026-03-01"));
    }

    // ── fail-closed 校验 ──

    @Test
    void createRejectsPairNotInLatestSuggestions() {
        var combinationExe = exe();
        assertThatThrownBy(() -> combinationExe.create("ma_golden_cross", "strong_open"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不在最新组合建议中");
    }

    @Test
    void createRejectsWhenEnrichedAnchorMissing() throws Exception {
        seedSuggestions("ma_golden_cross", "strong_open");
        var combinationExe = exe();
        assertThatThrownBy(() -> combinationExe.create("ma_golden_cross", "strong_open"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("enriched 数据不可用");
    }

    @Test
    void createRejectsUnknownChildBeforeWrite() throws Exception {
        seedSuggestions("ma_golden_cross", "no_such_strategy");
        seedEnrichedAnchor();
        var combinationExe = exe();
        assertThatThrownBy(() -> combinationExe.create("ma_golden_cross", "no_such_strategy"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("子策略不存在");
    }

    @Test
    void createRejectsNestedCompositeChild() throws Exception {
        seedEnrichedAnchor();
        var store = new CompositeStrategyStore(dataProps());
        CompositeStrategy inner = CompositeStrategy.guardianCombo(
                "ma_golden_cross", "strong_open", "甲", "乙");
        store.save(inner);
        seedSuggestions(inner.id(), "consecutive_limit_ups");
        var combinationExe = exe();
        assertThatThrownBy(() -> combinationExe.create(inner.id(), "consecutive_limit_ups"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能嵌套引用组合策略");
    }

    @Test
    void createRejectsAtCap() throws Exception {
        seedSuggestions("ma_golden_cross", "strong_open");
        seedEnrichedAnchor();
        var store = new CompositeStrategyStore(dataProps());
        for (int i = 0; i < CompositeStrategyStore.MAX_COMBOS; i++) {
            store.save(CompositeStrategy.guardianCombo("s" + i, "t" + i, "甲" + i, "乙" + i));
        }
        var combinationExe = exe();
        assertThatThrownBy(() -> combinationExe.create("ma_golden_cross", "strong_open"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("守护组合数量已达上限 (50)");
    }

    // ── 落地链 ──

    @Test
    void createPersistsComboAndBaselineThenIdempotent() throws Exception {
        seedSuggestions("ma_golden_cross", "strong_open");
        seedEnrichedAnchor();
        var combinationExe = exe();
        var created = combinationExe.create("ma_golden_cross", "strong_open");
        assertThat(created.get("ok")).isEqualTo(true);
        assertThat(created.get("created")).isEqualTo(true);
        String comboId = String.valueOf(created.get("strategy_id"));
        assertThat(comboId).startsWith("guardian_combo_");
        // 档案旁路落（trailing_reference + guardian_combination provenance）
        var profileStore = new GuardianProfileStore(dataProps());
        var profile = profileStore.find(comboId).orElseThrow();
        assertThat(profile.get("status")).isEqualTo("pending");
        @SuppressWarnings("unchecked")
        var baseline = (Map<String, Object>) profile.get("baseline");
        assertThat(baseline.get("kind")).isEqualTo("trailing_reference");
        assertThat(baseline.get("data_as_of")).isEqualTo("2026-03-01");
        @SuppressWarnings("unchecked")
        var provenance = (Map<String, Object>) baseline.get("provenance");
        assertThat(provenance.get("kind")).isEqualTo("guardian_combination");
        // 组合定义落档（子策略等权）
        var combo = new CompositeStrategyStore(dataProps()).find(comboId).orElseThrow();
        assertThat(combo.children()).hasSize(2);
        assertThat(combo.children().get(0).weight()).isEqualTo(0.5);
        assertThat(combo.children().get(1).weight()).isEqualTo(0.5);
        assertThat(combo.name()).contains("+");
        // 幂等：同对重创建 → created=false，档案不重建
        var again = combinationExe.create("strong_open", "ma_golden_cross");
        assertThat(again.get("created")).isEqualTo(false);
        assertThat(again.get("strategy_id")).isEqualTo(comboId);
    }

    // ── CompositeStrategyStore ──

    @Test
    void storeRoundTripAndListAndCorruptSkip() throws Exception {
        var store = new CompositeStrategyStore(dataProps());
        assertThat(store.list()).isEmpty();
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                "ma_golden_cross", "strong_open", "甲", "乙");
        store.save(combo);
        var found = store.find(combo.id()).orElseThrow();
        assertThat(found.id()).isEqualTo(combo.id());
        assertThat(found.name()).isEqualTo(combo.name());
        assertThat(found.children()).isEqualTo(combo.children());
        assertThat(found.maxHoldDays()).isNull();
        assertThat(store.count()).isEqualTo(1);
        assertThat(store.list().getFirst().id()).isEqualTo(combo.id());
        // 无 maxHoldDays 键的旧档（缺键 → null 缺省）
        CompositeStrategy withHold = new CompositeStrategy("combo_hold", "持有", "",
                List.of(new CompositeStrategy.Child("ma_golden_cross", 1.0)), 30);
        store.save(withHold);
        assertThat(store.find("combo_hold").orElseThrow().maxHoldDays()).isEqualTo(30);
        // 损坏档跳过不放大
        Path root = tempDir.resolve("user_data").resolve("strategies").resolve("composite");
        Files.writeString(root.resolve("combo_broken.json"), "{not json", StandardCharsets.UTF_8);
        assertThat(store.count()).isEqualTo(2);
        assertThatThrownBy(() -> store.find("../escape"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deleteRemovesComboIdempotent() throws Exception {
        // checkpoint §二十四：删除面——原子移除 + 幂等（缺席 false 不抛，上游
        // unlink missing_ok 同语义）；非法 id fail-closed 沿用 requireValidId。
        var store = new CompositeStrategyStore(dataProps());
        CompositeStrategy combo = store.save(CompositeStrategy.guardianCombo(
                "ma_golden_cross", "strong_open", "甲", "乙"));
        assertThat(store.delete(combo.id())).isTrue();
        assertThat(store.find(combo.id())).isEmpty();
        assertThat(store.count()).isZero();
        assertThat(store.delete(combo.id())).isFalse();
        assertThat(store.delete("absent")).isFalse();
        assertThatThrownBy(() -> store.delete("../escape"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
