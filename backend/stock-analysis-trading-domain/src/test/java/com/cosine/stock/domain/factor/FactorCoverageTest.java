package com.cosine.stock.domain.factor;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 覆盖档位推导单测（票 M4-05）：降级判定按 FactorSpec 依赖列在输入列集的可用性
 * 推导（非硬编码名单）。当前数据面（{@link FactorInputs#AVAILABLE_COLUMNS}，
 * turnover_rate 未接线 + 财务列不在面板）下恰为 <b>64 全功能 + 13 降级</b>
 * （turnover 系 6 + 财务 PIT 7）——工单档位分布由此锁定；数据面到位
 * （列进入输入集）即自动点亮，无需改代码（降级点亮语义）。
 */
class FactorCoverageTest {

    /** turnover 系 6（缺历史时点流通股本数据面）。 */
    static final Set<String> TURNOVER_FAMILY = Set.of(
            "turnover_rate", "turnover_ratio_5d", "turnover_z_60d",
            "log_float_mv", "turnover_mean_20d", "turnover_std_20d");

    /** 财务 PIT 7（缺 financials metrics 同步链路）。 */
    static final Set<String> FINANCIAL = Set.of(
            "pb_latest", "roe_latest", "gross_margin_latest", "net_margin_latest",
            "revenue_yoy_latest", "net_income_yoy_latest", "debt_ratio_latest");

    @Test
    void currentDataFaceYields64Available13Degraded() {
        FactorCoverage coverage = FactorCoverage.of(
                FactorRegistry.withBuiltinDefaults(), FactorInputs.AVAILABLE_COLUMNS);

        List<String> available = coverage.availableIds();
        List<FactorCoverage.Availability> degraded = coverage.degraded();

        assertThat(available).hasSize(64);
        assertThat(degraded).hasSize(13);

        // 目录顺序在可用侧保持（首元素 momentum_5d；FACTOR_COLUMNS 顺序不重排）
        assertThat(available.get(0)).isEqualTo("momentum_5d");
        // 可用集合不含任何降级成员
        assertThat(available.stream().noneMatch(TURNOVER_FAMILY::contains)).isTrue();
        assertThat(available.stream().noneMatch(FINANCIAL::contains)).isTrue();

        // 降级成员 = 恰好 turnover 系 6 + 财务 7
        Set<String> degradedIds = new HashSet<>(degraded.stream()
                .map(e -> e.spec().id()).toList());
        assertThat(degradedIds).isEqualTo(union(TURNOVER_FAMILY, FINANCIAL));
    }

    @Test
    void degradedReportsMissingRootCauseColumns() {
        FactorCoverage coverage = FactorCoverage.of(
                FactorRegistry.withBuiltinDefaults(), FactorInputs.AVAILABLE_COLUMNS);
        for (FactorCoverage.Availability e : coverage.degraded()) {
            if (TURNOVER_FAMILY.contains(e.spec().id())) {
                // turnover 系根因 = turnover_rate 列（base 自身或依赖展开后必含）
                assertThat(e.missingDependencies()).contains("turnover_rate");
            } else {
                // 财务 PIT：base 因子空依赖 → 解析为自身 id（列不在面板）
                assertThat(e.missingDependencies()).containsExactly(e.spec().id());
            }
        }
        // 全功能因子缺失清单为空
        assertThat(coverage.entries().stream().filter(FactorCoverage.Availability::available))
                .allSatisfy(e -> assertThat(e.missingDependencies()).isEmpty());
    }

    @Test
    void dataFaceArrivalLightsUpFactors() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        // turnover_rate 接线 → turnover 系 6 点亮（仅剩财务 7 降级）
        Set<String> wired = new HashSet<>(FactorInputs.AVAILABLE_COLUMNS);
        wired.add("turnover_rate");
        FactorCoverage coverage = FactorCoverage.of(registry, wired);
        assertThat(coverage.availableIds()).hasSize(70);
        assertThat(coverage.degraded()).hasSize(7);
        assertThat(coverage.degraded().stream().map(e -> e.spec().id()))
                .containsExactlyInAnyOrderElementsOf(FINANCIAL);
    }

    @Test
    void missingIndicatorColumnDegradesDependents() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        // 抽走 ma5 列 → ma5_bias 降级（依赖推导传播）
        Set<String> reduced = new HashSet<>(FactorInputs.AVAILABLE_COLUMNS);
        reduced.remove("ma5");
        FactorCoverage coverage = FactorCoverage.of(registry, reduced);
        assertThat(coverage.availableIds()).hasSize(63);
        FactorCoverage.Availability ma5Bias = coverage.degraded().stream()
                .filter(e -> e.spec().id().equals("ma5_bias")).findFirst().orElseThrow();
        assertThat(ma5Bias.missingDependencies()).containsExactly("ma5");
    }

    @Test
    void inputColumnSetsConsistent() {
        assertThat(FactorInputs.PANEL_COLUMNS).hasSize(48);
        assertThat(FactorInputs.AVAILABLE_COLUMNS).hasSize(47);
        assertThat(FactorInputs.NOT_WIRED).containsExactly("turnover_rate");
        // 可用集 ⊆ 面板集
        assertThat(FactorInputs.PANEL_COLUMNS)
                .containsAll(FactorInputs.AVAILABLE_COLUMNS);
    }

    private static Set<String> union(Set<String> a, Set<String> b) {
        Set<String> out = new HashSet<>(a);
        out.addAll(b);
        return out;
    }
}
