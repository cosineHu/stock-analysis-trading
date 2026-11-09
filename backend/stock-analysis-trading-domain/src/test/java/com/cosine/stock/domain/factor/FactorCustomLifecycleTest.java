package com.cosine.stock.domain.factor;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Set;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票 M4-06 领域面单元测试：生命周期合法迁移矩阵（fail-closed）+ 注册表运行期
 * id 方案 + composite 成员校验/循环引用拦截（含晚绑定环 A→B→A）。
 */
class FactorCustomLifecycleTest {

    // ── 生命周期矩阵 ─────────────────────────────────────────────────────

    @Test
    void legalTransitionsPass() {
        FactorLifecycle.requireTransition("draft", "active");
        FactorLifecycle.requireTransition("draft", "retired");   // 创建即弃用直达
        FactorLifecycle.requireTransition("active", "watch");
        FactorLifecycle.requireTransition("active", "retired");
        FactorLifecycle.requireTransition("watch", "retired");
        FactorLifecycle.requireTransition("active", "active");   // 同态 no-op
    }

    @Test
    void illegalTransitionsRejected() {
        assertThatThrownBy(() -> FactorLifecycle.requireTransition("draft", "watch"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FactorLifecycle.requireTransition("watch", "active"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FactorLifecycle.requireTransition("retired", "watch"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FactorLifecycle.requireTransition("retired", "draft"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FactorLifecycle.requireTransition("bogus", "active"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FactorLifecycle.requireTransition("draft", "bogus"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void statusStabilityLinkage() {
        assertThat(FactorLifecycle.stabilityOf("active")).isEqualTo("stable");
        assertThat(FactorLifecycle.stabilityOf("draft")).isEqualTo("experimental");
        assertThat(FactorLifecycle.stabilityOf("retired")).isEqualTo("experimental");
    }

    // ── 运行期 id 方案 ───────────────────────────────────────────────────

    @Test
    void registryIdPrefixScheme() {
        assertThat(CustomFactorSpecs.registryId(7, "uf_mom")).isEqualTo("u7_uf_mom");
        assertThat(CustomFactorSpecs.ownFactorId("u7_uf_mom", 7)).contains("uf_mom");
        assertThat(CustomFactorSpecs.ownFactorId("u7_uf_mom", 8)).isEmpty();
        assertThat(CustomFactorSpecs.ownUserIdOf("u7_uf_mom")).hasValue(7);
        // 内置 id 不误判（up_days_20d 以 u 开头但非 u{digits}_ 形态）
        assertThat(CustomFactorSpecs.ownUserIdOf("up_days_20d")).isEmpty();
        assertThat(CustomFactorSpecs.ownUserIdOf("momentum_5d")).isEmpty();
    }

    @Test
    void idSlugResolution() {
        assertThat(CustomFactorSpecs.resolveId("  uf_my_x  ", "l", "uf")).isEqualTo("uf_my_x");
        assertThat(CustomFactorSpecs.resolveId(null, "My Alpha!", "uf")).isEqualTo("uf_my_alpha");
        // slug 退化为裸前缀（纯中文 label）不再合成 {prefix}_f 放行——模式校验拒 400
        assertThat(CustomFactorSpecs.resolveId(null, "中文", "cf")).isEqualTo("cf");
        assertThatThrownBy(() -> CustomFactorSpecs.requireValidUserFacingId("cf", true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ── composite 成员/spec 装配 ─────────────────────────────────────────

    // ── C 组 #22 lang 契约（store.py to_spec lang 校验对偶） ─────────── */

    @Test
    void unknownLangRejected() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        CustomFactorRecord record = new CustomFactorRecord(0, 1, "custom", "uf_lang_x",
                "坏语言", "自定义", "rank(close)", null, "", "none", "draft", 1, "sql",
                null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(record, registry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知 lang");
    }

    @Test
    void pythonLangFailClosed() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        CustomFactorRecord record = new CustomFactorRecord(0, 1, "custom", "uf_lang_py",
                "py定义", "自定义", "rank(close)", null, "", "none", "draft", 1, "python",
                null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(record, registry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lang=python");
        // 大小写/空白归一后同样拒绝
        CustomFactorRecord padded = new CustomFactorRecord(0, 1, "custom", "uf_lang_py2",
                "py定义", "自定义", "rank(close)", null, "", "none", "draft", 1, " Python ",
                null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(padded, registry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lang=python");
    }

    @Test
    void registerRejectsPythonLangSpec() {
        // 注册面二道门禁（#20）：绕过 toSpec 动态注册 lang=python spec 被拦
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        FactorSpec base = FactorSpec.virtual("uf_gate_test", "门禁", "自定义", "描述",
                Set.of("close"), "close");
        FactorSpec python = new FactorSpec(base.id(), base.label(), base.group(),
                base.formulaText(), base.kind(), base.version(), base.dependencies(),
                base.warmupBars(), base.pit(), base.pitSource(), base.assetTypes(),
                base.scaleFree(), base.direction(), base.unit(), base.stability(),
                base.expression(), FactorSpec.LANG_PYTHON);
        assertThatThrownBy(() -> registry.register(python))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lang=python");
    }

    @Test
    void allBuiltinSpecsAreDslLang() {
        // 目录 77 条 + 热度族全为 dsl（lang 契约引入后行为零变化锚）
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        for (FactorSpec spec : registry.all(null, false)) {
            assertThat(spec.lang()).as(spec.id()).isEqualTo(FactorSpec.LANG_DSL);
        }
    }

    @Test
    void customSpecFromFormula() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        CustomFactorRecord record = new CustomFactorRecord(0, 1, "custom", "uf_test_a",
                "测试A", "自定义", "close / ts_delay(close, 5) - 1", null, "描述", "high",
                "draft", 1, null, null);
        FactorSpec spec = CustomFactorSpecs.toSpec(record, registry);
        assertThat(spec.id()).isEqualTo("u1_uf_test_a");
        assertThat(spec.kind()).isEqualTo(FactorSpec.Kind.CUSTOM);
        assertThat(spec.warmupBars()).isEqualTo(6);   // 窗口 n+1 = 6
        assertThat(spec.stability()).isEqualTo("experimental");
        assertThat(spec.expression()).isEqualTo("close / ts_delay(close, 5) - 1");
    }

    @Test
    void compileFailureRejected() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        CustomFactorRecord record = new CustomFactorRecord(0, 1, "custom", "uf_bad",
                "坏公式", "自定义", "clos + 1", null, "", "none", "draft", 1, null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(record, registry))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("E001");
    }

    @Test
    void compositeMembersNormalizedAndRegistered() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        // 先注册一个本用户自定义因子
        CustomFactorRecord base = new CustomFactorRecord(0, 1, "custom", "uf_inner",
                "内层", "自定义", "rank(close)", null, "", "none", "active", 1, null, null);
        registry.register(CustomFactorSpecs.toSpec(base, registry));

        Map<String, Double> members = new LinkedHashMap<>();
        members.put("uf_inner", 2.0);        // 用户面 slug → 运行期 id
        members.put("momentum_5d", -1.5);    // 内置因子原样
        CustomFactorRecord composite = new CustomFactorRecord(0, 1, "composite", "cf_mix",
                "混合", "组合", null, members, "", "low", "draft", 1, null, null);
        FactorSpec spec = CustomFactorSpecs.toSpec(composite, registry);
        assertThat(spec.kind()).isEqualTo(FactorSpec.Kind.COMPOSITE);
        assertThat(spec.expression()).isEqualTo("2*zscore(u1_uf_inner) + -1.5*zscore(momentum_5d)");
        assertThat(spec.dependencies()).contains("close");
        assertThat(spec.stability()).isEqualTo("experimental");
    }

    @Test
    void compositeMemberValidation() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        CustomFactorRecord zeroWeight = new CustomFactorRecord(0, 1, "composite", "cf_z",
                "零权", "组合", null, Map.of("momentum_5d", 0.0, "close", 1.0), "", "none",
                "draft", 1, null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(zeroWeight, registry))
                .hasMessageContaining("权重不能为 0");

        CustomFactorRecord selfRef = new CustomFactorRecord(0, 1, "composite", "cf_self",
                "自引用", "组合", null, Map.of("cf_self", 1.0, "momentum_5d", 1.0), "", "none",
                "draft", 1, null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(selfRef, registry))
                .hasMessageContaining("不能引用自身");

        CustomFactorRecord oneMember = new CustomFactorRecord(0, 1, "composite", "cf_one",
                "单成员", "组合", null, Map.of("momentum_5d", 1.0), "", "none",
                "draft", 1, null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(oneMember, registry))
                .hasMessageContaining("2~8");

        CustomFactorRecord crossUser = new CustomFactorRecord(0, 1, "composite", "cf_x",
                "越权", "组合", null, Map.of("u9_uf_other", 1.0, "momentum_5d", 1.0), "",
                "none", "draft", 1, null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(crossUser, registry))
                .hasMessageContaining("未知成员因子");
    }

    @Test
    void lateBoundReferenceCycleRejected() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        // A（custom）注册：引用内置
        CustomFactorRecord a = new CustomFactorRecord(0, 1, "custom", "uf_cyc_a",
                "环A", "自定义", "rank(close)", null, "", "none", "draft", 1, null, null);
        registry.register(CustomFactorSpecs.toSpec(a, registry));
        // B（composite）引用 A：合法
        CustomFactorRecord b = new CustomFactorRecord(0, 1, "composite", "cf_cyc_b",
                "环B", "组合", null,
                Map.of("uf_cyc_a", 1.0, "momentum_5d", 1.0), "", "none", "draft", 1, null, null);
        registry.register(CustomFactorSpecs.toSpec(b, registry));
        // A 更新（bumped）引用 B → A→B→A 环，保存期拒绝（晚绑定盲区）
        CustomFactorRecord a2 = new CustomFactorRecord(0, 1, "custom", "uf_cyc_a",
                "环A2", "自定义", "rank(close) + zscore(u1_cf_cyc_b)", null, "", "none",
                "draft", 2, null, null);
        assertThatThrownBy(() -> CustomFactorSpecs.toSpec(a2, registry))
                .hasMessageContaining("循环");
    }
}
