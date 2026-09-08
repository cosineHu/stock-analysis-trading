package com.cosine.stock.testfix;

import com.cosine.stock.domain.factor.FactorDsl;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M4-05 注册表 golden：{@link FactorRegistry} 77 内置目录对拍 vendored TSP
 * {@code app/factors/registry.py} 真跑产物（registry-golden.json，生成脚本
 * {@code scripts/testfix/generate_factor_dsl_golden.py}，baseline e9359c4fa77e）。
 *
 * <p>锁定面（对齐 TSP tests/test_factor_registry.py 快照纪律）：目录<b>顺序</b>
 * （= 历史 FACTOR_COLUMNS，mining_schedule 取前 48，首元素 momentum_5d，不得重排）、
 * id/label/group/公式描述/kind/version/依赖（声明 + 递归展开）/预热/pit/pit_source/
 * asset_types/scale_free/direction/unit/stability 逐字段逐项一致；77 = 25 base +
 * 52 virtual；财务 7 项 pit + 仅股票（etf 过滤 70 项）；基准列集合一致。
 */
class FactorRegistryGoldenTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    static JsonNode golden;
    static FactorRegistry registry;

    @BeforeAll
    static void load() throws Exception {
        golden = JSON.readTree(FactorRegistryGoldenTest.class.getResource("/factors/registry-golden.json"));
        registry = FactorRegistry.withBuiltinDefaults();
    }

    @Test
    void catalogMatchesTspRegistryItemByItemInOrder() {
        JsonNode factors = golden.path("factors");
        List<FactorSpec> actual = registry.builtins();

        assertThat(actual).hasSize(factors.size());
        assertThat(actual).hasSize(77);

        for (int i = 0; i < factors.size(); i++) {
            JsonNode e = factors.get(i);
            FactorSpec spec = actual.get(i);
            String where = "[" + i + "] " + spec.id();
            assertThat(spec.id()).as("顺序/id %s", where).isEqualTo(e.path("id").asText());
            assertThat(spec.label()).as("label %s", where).isEqualTo(e.path("label").asText());
            assertThat(spec.group()).as("group %s", where).isEqualTo(e.path("group").asText());
            assertThat(spec.formulaText()).as("formula %s", where).isEqualTo(e.path("formula").asText());
            assertThat(spec.kind().name().toLowerCase())
                    .as("kind %s", where).isEqualTo(e.path("kind").asText());
            assertThat(spec.version()).as("version %s", where).isEqualTo(e.path("version").asInt());
            assertThat(spec.dependencies())
                    .as("deps %s", where).isEqualTo(sorted(e.path("dependencies")));
            assertThat(spec.warmupBars())
                    .as("warmup %s", where).isEqualTo(e.path("warmup_bars").asInt());
            assertThat(spec.pit()).as("pit %s", where).isEqualTo(e.path("pit").asBoolean());
            assertThat(spec.pitSource().name().toLowerCase())
                    .as("pit_source %s", where).isEqualTo(e.path("pit_source").asText());
            assertThat(spec.assetTypes())
                    .as("asset_types %s", where).isEqualTo(sorted(e.path("asset_types")));
            assertThat(spec.scaleFree())
                    .as("scale_free %s", where).isEqualTo(e.path("scale_free").asBoolean());
            assertThat(spec.direction())
                    .as("direction %s", where).isEqualTo(e.path("direction").asText());
            assertThat(spec.unit()).as("unit %s", where).isEqualTo(e.path("unit").asText());
            assertThat(spec.stability())
                    .as("stability %s", where).isEqualTo(e.path("stability").asText());
        }
    }

    @Test
    void countsKindsAndHistoryAnchors() {
        List<FactorSpec> all = registry.builtins();
        long base = all.stream().filter(s -> s.kind() == FactorSpec.Kind.BASE).count();
        long virtual = all.stream().filter(s -> s.kind() == FactorSpec.Kind.VIRTUAL).count();
        assertThat(base).isEqualTo(25);
        assertThat(virtual).isEqualTo(52);
        assertThat(all.get(0).id()).isEqualTo("momentum_5d");   // 挖掘调度前缀锚点
        assertThat(all.size()).isGreaterThanOrEqualTo(48);

        List<FactorSpec> financial = all.stream().filter(FactorSpec::pit).toList();
        assertThat(financial).hasSize(7);
        assertThat(financial).allSatisfy(s -> {
            assertThat(s.pitSource()).isEqualTo(FactorSpec.PitSource.FINANCIAL_ANNOUNCE);
            assertThat(s.assetTypes()).isEqualTo(Set.of("stock"));
        });
        // etf 过滤 = 77 − 财务 7（TSP test_asset_type_filter 同语义）
        assertThat(registry.all("etf", false)).hasSize(70);
        assertThat(registry.all("stock", false)).hasSize(77);
    }

    @Test
    void expandedDependenciesMatchTspRecursion() {
        JsonNode factors = golden.path("factors");
        for (JsonNode e : factors) {
            FactorSpec spec = registry.get(e.path("id").asText());
            assertThat(registry.dependenciesOf(spec.id()))
                    .as("expanded deps: %s", spec.id())
                    .isEqualTo(sorted(e.path("expanded_dependencies")));
        }
        // TSP test_get_factor_and_dependencies：未知 id 原样保留
        assertThat(registry.dependenciesOf("__nope__")).containsExactly("__nope__");
    }

    @Test
    void baseColumnsMatchTsp() {
        assertThat(FactorDsl.BASE_COLUMNS).isEqualTo(sorted(golden.path("base_columns")));
        assertThat(FactorDsl.BASE_COLUMNS).contains("close");
        assertThat(FactorDsl.BASE_COLUMNS).doesNotContain("clos");
    }

    private static Set<String> sorted(JsonNode array) {
        Set<String> out = new TreeSet<>();
        array.forEach(v -> out.add(v.asText()));
        return out;
    }
}
