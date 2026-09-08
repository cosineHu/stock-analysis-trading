package com.cosine.stock.app.factor;

import com.cosine.stock.domain.factor.CompiledFormula;
import com.cosine.stock.domain.factor.FactorCoverage;
import com.cosine.stock.domain.factor.FactorDsl;
import com.cosine.stock.domain.factor.FactorInputs;
import com.cosine.stock.domain.factor.FactorMaterializer;
import com.cosine.stock.domain.factor.FactorMatrix;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;
import com.cosine.stock.domain.factor.HeatColumns;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.hotness.FuyaoHotSnapshotRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M4-08：排名因子族在合成累积历史上值正确 + 冷启动/无数据 null 降级。
 * 注册面（经 register public API、目录顺序不重排）、目录覆盖档位降级标注、
 * 原生计算器口径（level=1/rank、change=(prev−cur)/prev、稀疏快照如实 null）、
 * HotnessColumnLoader 列注入对齐（(symbol,date) 精确匹配、缺快照 NaN）。
 */
class HeatRankFactorTest {

    static final String A = "000001.SZ";
    static final String B = "600519.SH";
    static final LocalDate D1 = LocalDate.of(2026, 9, 1);
    static final LocalDate D2 = LocalDate.of(2026, 9, 2);
    static final LocalDate D3 = LocalDate.of(2026, 9, 3);
    static final LocalDate D4 = LocalDate.of(2026, 9, 4);

    /** 注册表（builtins + 经 register API 追加热度族——Spring 装配同源 specs()）。 */
    static FactorRegistry registry() {
        FactorRegistry registry = FactorRegistry.withBuiltinDefaults();
        for (FactorSpec spec : HotnessFactorRegistrar.specs()) {
            registry.register(spec);
        }
        return registry;
    }

    /** 合成面板：2 标的 × 4 交易日，(symbol,date) 升序；heat_rank 列可选注入。 */
    static FactorMatrix panel(Map<String, double[]> extra) {
        List<String> symbols = List.of(A, A, A, A, B, B, B, B);
        List<LocalDate> dates = List.of(D1, D2, D3, D4, D1, D2, D3, D4);
        Map<String, double[]> columns = new LinkedHashMap<>();
        columns.put("close", new double[]{10, 11, 12, 13, 20, 21, 22, 23});
        if (extra != null) {
            columns.putAll(extra);
        }
        return FactorMatrix.of(symbols, dates, columns);
    }

    // ---------------- 注册面 + 目录覆盖档位 ----------------

    @Test
    void registersViaPublicApiAppendingAfterCatalog() {
        FactorRegistry registry = registry();
        assertThat(registry.get("heat_rank_level")).isNotNull();
        assertThat(registry.get("heat_rank_change")).isNotNull();
        assertThat(registry.size()).isEqualTo(79);   // 77 builtin + 2 动态追加

        // 目录顺序不重排：builtins() 恒 77、动态因子按注册序追加在 all() 尾部
        assertThat(registry.builtins()).hasSize(77);
        assertThat(registry.builtins().get(0).id()).isEqualTo("momentum_5d");
        List<FactorSpec> all = registry.all(null, false);
        assertThat(all.get(77).id()).isEqualTo("heat_rank_level");
        assertThat(all.get(78).id()).isEqualTo("heat_rank_change");

        // spec 形状：virtual + 原生计算器（expression null）+ 依赖 = heat 列 + 热度组
        FactorSpec level = registry.get("heat_rank_level");
        assertThat(level.kind()).isEqualTo(FactorSpec.Kind.VIRTUAL);
        assertThat(level.expression()).isNull();
        assertThat(level.dependencies()).containsExactly(HeatColumns.RANK);
        assertThat(level.group()).isEqualTo("热度");
        assertThat(level.warmupBars()).isEqualTo(1);
        assertThat(registry.get("heat_rank_change").warmupBars()).isEqualTo(2);
        assertThat(registry.dependenciesOf("heat_rank_change")).containsExactly(HeatColumns.RANK);
        // 资产面 = 仅股票（fuyao 热榜为 A 股票池，无 etf 数据面——目录 etf 过滤不含热度族）
        assertThat(level.assetTypes()).containsExactly("stock");
        assertThat(registry.get("heat_rank_change").assetTypes()).containsExactly("stock");
    }

    @Test
    void catalogCoverageMarksHeatFamilyDegradedUntilColumnWired() {
        FactorRegistry registry = registry();
        // 目录覆盖档位按静态输入列集推导：heat_rank 不在 AVAILABLE_COLUMNS →
        // 降级标注（数据面未就绪），缺失根因列如实透出（降级点亮）
        FactorCoverage coverage = FactorCoverage.of(registry, FactorInputs.AVAILABLE_COLUMNS);
        Map<String, FactorCoverage.Availability> byId = new HashMap<>();
        coverage.entries().forEach(e -> byId.put(e.spec().id(), e));

        assertThat(byId.get("heat_rank_level").available()).isFalse();
        assertThat(byId.get("heat_rank_level").missingDependencies())
                .containsExactly(HeatColumns.RANK);
        assertThat(byId.get("heat_rank_change").available()).isFalse();
        // 与既有 13 降级并列：13 + 2 热度
        assertThat(coverage.degraded()).hasSize(15);
        assertThat(coverage.availableIds()).hasSize(64);
    }

    // ---------------- 合成累积历史上值正确 ----------------

    @Test
    void valuesOnSyntheticAccumulatedHistory() {
        FactorRegistry registry = registry();
        // A: 5→3→2→1（连续快照）；B: 2→缺→4→6（稀疏快照——无排名日如实 NaN）
        double[] heatRank = {5, 3, 2, 1, 2, Double.NaN, 4, 6};
        Map<String, double[]> extra = new LinkedHashMap<>();
        extra.put(HeatColumns.RANK, heatRank);
        FactorMatrix matrix = FactorMaterializer.materialize(
                panel(extra), List.of("heat_rank_level", "heat_rank_change"), registry);

        assertThat(matrix.hasColumn("heat_rank_level")).isTrue();
        // 排名水平 = 1 / 排名（越大越热；NaN 缺值不补零）
        assertColumn(matrix.column("heat_rank_level"), new double[]{
                1.0 / 5, 1.0 / 3, 1.0 / 2, 1.0,
                1.0 / 2, Double.NaN, 1.0 / 4, 1.0 / 6});

        // 排名变化率 = (前一日名次 − 当日名次) / 前一日名次（正 = 提升）；
        // 段首无前日 → NaN；邻行缺值（快照稀疏）→ NaN 不跨缺值插补
        assertColumn(matrix.column("heat_rank_change"), new double[]{
                Double.NaN,                       // A 段首
                (5 - 3) / 5.0,                    // 0.4 提升
                (3 - 2) / 3.0,                    // 1/3 提升
                (2 - 1) / 2.0,                    // 0.5 提升
                Double.NaN,                       // B 段首
                Double.NaN,                       // 当日缺值
                Double.NaN,                       // 前日缺值
                (4.0 - 6) / 4.0});                // -0.5 滑落
    }

    // ---------------- 冷启动 / 无数据降级 ----------------

    @Test
    void coldStartWithoutHeatColumnDegradesToNullFailClosed() {
        FactorRegistry registry = registry();
        FactorMatrix bare = panel(null);

        // 列不入面板 → 物化跳过（票05 既有降级路径：列缺席而非报错/补零）
        FactorMatrix materialized = FactorMaterializer.materialize(
                bare, List.of("heat_rank_level", "heat_rank_change"), registry);
        assertThat(materialized.hasColumn("heat_rank_level")).isFalse();
        assertThat(materialized.hasColumn("heat_rank_change")).isFalse();

        // 引用面 fail-closed：编译 OK 但缺列 → 求值 null（E013 语义，TrialExe 映射 400）
        CompiledFormula compiled = FactorDsl.compile("heat_rank_level", registry);
        assertThat(compiled.ok()).isTrue();
        assertThat(compiled.dependencies()).containsExactly(HeatColumns.RANK);
        assertThat(compiled.missingColumns(bare))
                .containsExactly(HeatColumns.RANK, "heat_rank_level");
        assertThat(compiled.expression().eval(bare)).isNull();
    }

    // ---------------- HotnessColumnLoader 列注入链 ----------------

    @Test
    void columnLoaderInjectsAccumulatedSnapshotsAlignedToPanelRows() {
        // 假累积仓（纯覆写不触库）；exe 走纯读重载（零网络）
        FuyaoHotSnapshotRepository fakeRepository = new FuyaoHotSnapshotRepository(null) {
            @Override
            public List<RankPoint> rankPoints(String board, LocalDate from, LocalDate to) {
                return List.of(
                        new RankPoint(A, D1, 5),
                        new RankPoint(A, D2, 3),
                        new RankPoint(B, D1, 2));
            }
        };
        HotnessDataExe exe = new HotnessDataExe(
                new FuyaoClient(WebClient.builder().baseUrl("http://127.0.0.1:1").build(),
                        t -> {
                        }),
                (userId, provider) -> Optional.empty(),
                fakeRepository, ClockStub.system(), 300, 365);
        HotnessColumnLoader loader = new HotnessColumnLoader(exe, fakeRepository);

        FactorRegistry registry = registry();
        FactorMatrix injected = loader.inject(panel(null));
        assertThat(injected.hasColumn(HeatColumns.RANK)).isTrue();

        // (symbol,date) 精确匹配对齐；无快照日 → NaN（不前向填充冒充）
        assertColumn(injected.column(HeatColumns.RANK), new double[]{
                5, 3, Double.NaN, Double.NaN,
                2, Double.NaN, Double.NaN, Double.NaN});

        // 注入后因子链打通：物化出值
        FactorMatrix materialized = FactorMaterializer.materialize(
                injected, List.of("heat_rank_level"), registry);
        assertColumn(materialized.column("heat_rank_level"), new double[]{
                1.0 / 5, 1.0 / 3, Double.NaN, Double.NaN,
                1.0 / 2, Double.NaN, Double.NaN, Double.NaN});

        // 累积历史为空 → 面板原样返回（列缺席 = 降级，零报错）
        FuyaoHotSnapshotRepository emptyRepository = new FuyaoHotSnapshotRepository(null) {
            @Override
            public List<RankPoint> rankPoints(String board, LocalDate from, LocalDate to) {
                return List.of();
            }
        };
        HotnessColumnLoader emptyLoader = new HotnessColumnLoader(exe, emptyRepository);
        FactorMatrix untouched = emptyLoader.inject(panel(null));
        assertThat(untouched.hasColumn(HeatColumns.RANK)).isFalse();
    }

    /** NaN≡null 逐元素断言（FactorDslTest 同款：NaN 位断言 isNaN，其余 isEqualTo）。 */
    private static void assertColumn(double[] actual, double[] expected) {
        assertThat(actual).hasSize(expected.length);
        for (int i = 0; i < expected.length; i++) {
            if (Double.isNaN(expected[i])) {
                assertThat(actual[i])
                        .as("行 %d 应为 NaN(≡null), 实际 %s", i, actual[i])
                        .isNaN();
            } else {
                assertThat(actual[i])
                        .as("行 %d 应为 %s", i, expected[i])
                        .isEqualTo(expected[i]);
            }
        }
    }

    /** 固定钟（loader 纯读路径不消费时刻，占位注入）。 */
    private static final class ClockStub extends java.time.Clock {

        static java.time.Clock system() {
            return new ClockStub();
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneId.of("UTC");
        }

        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public java.time.Instant instant() {
            return java.time.Instant.EPOCH;
        }
    }
}
