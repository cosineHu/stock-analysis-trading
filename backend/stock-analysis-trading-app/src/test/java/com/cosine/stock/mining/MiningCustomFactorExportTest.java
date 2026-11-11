package com.cosine.stock.mining;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.mining.MiningCustomFactorExporter;
import com.cosine.stock.app.mining.MiningDataPlane;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.infrastructure.storage.factor.CustomFactorRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票 M4.5-06① 自定义因子导出证据（TSP factors/store.py + api/factors.py create
 * 路径逐键对齐）：定义 JSON 形状/键序、引用链闭合（cf members + custom 公式
 * 运行期 id 词元双路）、断链/越权 fail-closed、factor_names 运行期 id → slug
 * 归一与落盘重建。格式装配全部为 {@code MiningCustomFactorExporter} 静态纯函数
 * （测试包位 com.cosine.stock.mining 随工单路径，MiningAutoScreenGateTest 同式）；
 * 落盘路径经仓储/数据面子类桩直测——无 Testcontainers（数据面为纯文件系统）。
 */
class MiningCustomFactorExportTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long USER = 5L;

    // ───────────────────────────── 行构造（CustomFactorRow 直构，无 DB）

    private static CustomFactorRepository.CustomFactorRow row(String kind, String factorId,
                                                              String formula, String membersJson,
                                                              String status) {
        Instant created = Instant.parse("2026-01-02T03:04:05Z");
        // archived/archivedAt（V35 归档族）缺省未归档——挖掘导出与归档位无关
        return new CustomFactorRepository.CustomFactorRow(1, USER, kind, factorId,
                "动量因子", "自定义", formula, membersJson, "备注", "high", status, 3,
                false, null, created, created.plusSeconds(60));
    }

    // ───────────────────────────── 定义 JSON 逐键（store.py save_one 可回读形状）

    @Test
    void customDefinitionMatchesTspStoreShape() throws Exception {
        Map<String, Object> def = MiningCustomFactorExporter.toDefinition(
                row("custom", "uf_mom", "0.5*zscore(u5_uf_mom) + rsi_14", null, "active"),
                USER, java.util.Set.of("uf_mom"));

        // 键序逐键对齐 api/factors.py create_custom_factor definition 字面量
        assertThat(def.keySet()).containsExactly("id", "kind", "version", "label", "group",
                "formula", "description", "direction", "status", "created_at", "updated_at");
        assertThat(def.get("id")).isEqualTo("uf_mom");
        assertThat(def.get("kind")).isEqualTo("custom");
        assertThat(def.get("version")).isEqualTo(3);
        assertThat(def.get("formula")).isEqualTo("0.5*zscore(uf_mom) + rsi_14");
        assertThat(def.get("description")).isEqualTo("备注");
        assertThat(def.get("direction")).isEqualTo("high");
        assertThat(def.get("status")).isEqualTo("active");
        // TSP store._now() 同形：秒精度、无时区后缀（元数据键，回读不解析）
        assertThat(def.get("created_at")).isEqualTo("2026-01-02T03:04:05");
        assertThat(def.get("updated_at")).isEqualTo("2026-01-02T03:05:05");
        // composite 专属键不出现在 custom 定义
        assertThat(def).doesNotContainKey("members");
    }

    @Test
    void compositeDefinitionMatchesTspStoreShape() {
        Map<String, Object> def = MiningCustomFactorExporter.toDefinition(
                row("composite", "cf_combo", null,
                        "{\"u5_uf_mom\":0.6,\"u5_cf_x\":0.2,\"rsi_14\":0.2}", "active"),
                USER, java.util.Set.of("uf_mom", "cf_x", "cf_combo"));

        // composite 以 members 替换 formula（TSP composite 定义无 formula 键——
        // formula_text 由 to_spec 从 members 重推导）；键序同 create_composite_factor
        assertThat(def.keySet()).containsExactly("id", "kind", "version", "label", "group",
                "members", "description", "direction", "status", "created_at", "updated_at");
        assertThat(def).doesNotContainKey("formula");
        @SuppressWarnings("unchecked")
        Map<String, Double> members = (Map<String, Double>) def.get("members");
        // 本用户运行期 id → 用户面 slug；内置因子键原样（sidecar 注册表同键可见）
        assertThat(members).containsExactly(
                entryOf("uf_mom", 0.6), entryOf("cf_x", 0.2), entryOf("rsi_14", 0.2));
    }

    private static Map.Entry<String, Double> entryOf(String key, double weight) {
        return Map.entry(key, weight);
    }

    // ───────────────────────────── NaN/Infinity 不入 JSON（fail-closed）

    @Test
    void nonFiniteWeightFailsClosed() {
        // Jackson 严格 JSON 拒 NaN 字面量，但 1e999 溢出解析为 Infinity——可达路径
        assertThatThrownBy(() -> MiningCustomFactorExporter.toDefinition(
                row("composite", "cf_combo", null, "{\"u5_uf_mom\": 1e999}", "active"),
                USER, java.util.Set.of("uf_mom")))
                .isInstanceOf(BizException.class)
                .extracting("errCode").isEqualTo(MiningErrors.PARAM_INVALID);
    }

    @Test
    void malformedMembersFailClosed() {
        assertThatThrownBy(() -> MiningCustomFactorExporter.toDefinition(
                row("composite", "cf_combo", null, "{not-json", "active"),
                USER, java.util.Set.of("cf_combo")))
                .isInstanceOf(BizException.class)
                .extracting("errCode").isEqualTo(MiningErrors.PARAM_INVALID);
        assertThatThrownBy(() -> MiningCustomFactorExporter.toDefinition(
                row("composite", "cf_combo", null, null, "active"),
                USER, java.util.Set.of("cf_combo")))
                .isInstanceOf(BizException.class)
                .extracting("errCode").isEqualTo(MiningErrors.PARAM_INVALID);
    }

    // ───────────────────────────── 引用链闭合（active 种子 + 双路扩展）

    @Test
    void closureExportsActivePlusReferenceChain() {
        List<CustomFactorRepository.CustomFactorRow> rows = List.of(
                // 独立 draft：非种子且无人引用 → 不导出
                row("custom", "uf_drafted", "close/open", null, "draft"),
                // active custom 引用 active custom（公式运行期 id 词元路）
                row("custom", "uf_top", "u5_uf_base + 1", null, "active"),
                // active composite 引用 custom（members 键路，含被引用者 status=draft——
                // TSP load_into_registry 全量注册语义：被引用无论状态一并导出）
                row("composite", "cf_combo", null, "{\"u5_uf_drafted\": 0.5, \"turnover_rate\": 0.5}",
                        "active"),
                // 依赖（依赖者在前也要闭合）
                row("custom", "uf_base", "close/shift(close,1)", null, "active"));

        List<String> exported = MiningCustomFactorExporter.closure(rows, USER).stream()
                .map(CustomFactorRepository.CustomFactorRow::factorId).toList();

        assertThat(exported).containsExactlyInAnyOrder("uf_top", "uf_base", "cf_combo", "uf_drafted");
        assertThat(exported).doesNotContain("uf_absent");
    }

    @Test
    void closureIsEmptyWithoutActiveSeeds() {
        List<CustomFactorRepository.CustomFactorRow> rows = List.of(
                row("custom", "uf_drafted", "close/open", null, "draft"));
        assertThat(MiningCustomFactorExporter.closure(rows, USER)).isEmpty();
    }

    // ───────────────────────────── fail-closed：断链 / 越权

    @Test
    void danglingMemberReferenceFailsClosed() {
        List<CustomFactorRepository.CustomFactorRow> rows = List.of(
                row("composite", "cf_combo", null, "{\"u5_uf_ghost\": 1.0}", "active"));
        assertThatThrownBy(() -> MiningCustomFactorExporter.closure(rows, USER))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("u5_uf_ghost")   // safe() 回显（下划线在白名单内）
                .extracting("errCode")
                .isEqualTo(MiningErrors.DATA_UNAVAILABLE);
    }

    @Test
    void foreignOwnerReferenceFailsClosed() {
        // 保存期 requireOwnRefs 已拒跨用户引用；出现即数据损坏（勘察裁决：不可达
        // 形态 fail-closed，不静默导出他用户因子）
        List<CustomFactorRepository.CustomFactorRow> rows = List.of(
                row("composite", "cf_combo", null, "{\"u7_uf_theirs\": 1.0}", "active"));
        assertThatThrownBy(() -> MiningCustomFactorExporter.closure(rows, USER))
                .isInstanceOf(BizException.class)
                .extracting("errCode")
                .isEqualTo(MiningErrors.DATA_UNAVAILABLE);
        assertThatThrownBy(() -> MiningCustomFactorExporter.translateFormula(
                "u7_uf_theirs + 1", USER, java.util.Set.of("uf_mom")))
                .isInstanceOf(BizException.class)
                .extracting("errCode")
                .isEqualTo(MiningErrors.DATA_UNAVAILABLE);
    }

    // ───────────────────────────── 公式词元归一（边界：同前缀 slug 家族）

    @Test
    void translateFormulaRewritesOwnTokensOnly() {
        // 贪婪词元：u5_uf_mom_x 整体为一个 slug，不撕裂为 u5_uf_mom
        String out = MiningCustomFactorExporter.translateFormula(
                "0.5*zscore(u5_uf_mom) + u5_uf_mom_x/2 + rsi_14",
                USER, java.util.Set.of("uf_mom", "uf_mom_x"));
        assertThat(out).isEqualTo("0.5*zscore(uf_mom) + uf_mom_x/2 + rsi_14");

        // 断链（已知集不含）fail-closed
        assertThatThrownBy(() -> MiningCustomFactorExporter.translateFormula(
                "u5_uf_ghost + 1", USER, java.util.Set.of("uf_mom")))
                .isInstanceOf(BizException.class)
                .extracting("errCode")
                .isEqualTo(MiningErrors.DATA_UNAVAILABLE);
    }

    @Test
    void translateMemberKeyResolvesOwnership() {
        // 本用户运行期 id → slug；断链拒止；他用户运行期 id 拒止；内置/基准列原样
        assertThat(MiningCustomFactorExporter.translateMemberKey(
                "u5_uf_mom", USER, java.util.Set.of("uf_mom"))).isEqualTo("uf_mom");
        assertThat(MiningCustomFactorExporter.translateMemberKey(
                "turnover_rate", USER, java.util.Set.of())).isEqualTo("turnover_rate");
        assertThatThrownBy(() -> MiningCustomFactorExporter.translateMemberKey(
                "u5_uf_ghost", USER, java.util.Set.of("uf_mom")))
                .isInstanceOf(BizException.class)
                .extracting("errCode")
                .isEqualTo(MiningErrors.DATA_UNAVAILABLE);
        assertThatThrownBy(() -> MiningCustomFactorExporter.translateMemberKey(
                "u7_uf_theirs", USER, java.util.Set.of()))
                .isInstanceOf(BizException.class)
                .extracting("errCode")
                .isEqualTo(MiningErrors.DATA_UNAVAILABLE);
    }

    // ───────────────────────────── 落盘 + factor_names 归一（子类桩，无 DB）

    @Test
    void exportActiveWritesStoreAndNormalizesFactorNames(@TempDir Path tempDir) throws Exception {
        List<CustomFactorRepository.CustomFactorRow> rows = List.of(
                row("custom", "uf_drafted", "close/open", null, "draft"),
                row("composite", "cf_combo", null, "{\"u5_uf_mom\": 0.5, \"rsi_14\": 0.5}",
                        "active"),
                row("custom", "uf_mom", "close/shift(close,1)", null, "active"));
        MiningCustomFactorExporter exporter = new MiningCustomFactorExporter(
                stubRepo(rows), stubPlane(tempDir));

        // 上一 run 的遗留导出（他用户同名 slug 旧版本）——导出前须清空重建
        Path storeDir = tempDir.resolve("user_data").resolve("custom_factors");
        Files.createDirectories(storeDir);
        Files.writeString(storeDir.resolve("uf_mom.json"), "{\"stale\": true}");

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("factor_names", List.of("u5_cf_combo", "rsi_14", "u5_uf_drafted"));

        List<String> exported = exporter.exportActive(USER, request);

        // 清单 = active + 引用链（cf_combo 引 uf_mom；独立 draft 不导出）
        assertThat(exported).containsExactlyInAnyOrder("cf_combo", "uf_mom");
        // 旧文件被清，文件名 = definition["id"]（store.py save_one 语义）
        try (var files = Files.list(storeDir)) {
            assertThat(files.map(p -> p.getFileName().toString()).sorted())
                    .containsExactly("cf_combo.json", "uf_mom.json");
        }
        // 落盘内容可回读且形状正确（load_into_registry → to_spec 契约面）
        JsonNode cfFile = JSON.readTree(Files.readString(storeDir.resolve("cf_combo.json")));
        assertThat(cfFile.get("id").asText()).isEqualTo("cf_combo");
        assertThat(cfFile.get("kind").asText()).isEqualTo("composite");
        assertThat(cfFile.get("members").get("uf_mom").asDouble()).isEqualTo(0.5);
        assertThat(cfFile.get("members").get("rsi_14").asDouble()).isEqualTo(0.5);
        JsonNode ufFile = JSON.readTree(Files.readString(storeDir.resolve("uf_mom.json")));
        assertThat(ufFile.get("id").asText()).isEqualTo("uf_mom");
        assertThat(ufFile.get("formula").asText()).isEqualTo("close/shift(close,1)");

        // factor_names：已导出运行期 id → slug；内置原样；未导出（draft）原样交
        // worker known_ids 门 fail-closed
        @SuppressWarnings("unchecked")
        List<String> names = (List<String>) request.get("factor_names");
        assertThat(names).containsExactly("cf_combo", "rsi_14", "u5_uf_drafted");
    }

    @Test
    void exportActiveWithoutActivesStillResetsStore(@TempDir Path tempDir) throws Exception {
        MiningCustomFactorExporter exporter = new MiningCustomFactorExporter(
                stubRepo(List.of(row("custom", "uf_drafted", "close/open", null, "draft"))),
                stubPlane(tempDir));
        Path storeDir = tempDir.resolve("user_data").resolve("custom_factors");
        Files.createDirectories(storeDir);
        Files.writeString(storeDir.resolve("stale.json"), "{}");

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("factor_names", List.of("rsi_14"));

        assertThat(exporter.exportActive(USER, request)).isEmpty();
        try (var files = Files.list(storeDir)) {
            assertThat(files.findAny()).isEmpty();   // 遗留清空：本 run 注册表面 = 空
        }
        assertThat(request.get("factor_names")).isEqualTo(List.of("rsi_14"));
    }

    // ───────────────────────────── 桩（覆写读路径；JdbcTemplate 不触库）

    private static CustomFactorRepository stubRepo(
            List<CustomFactorRepository.CustomFactorRow> rows) {
        return new CustomFactorRepository(null) {
            @Override
            public List<CustomFactorRow> list(long userId) {
                return new ArrayList<>(rows);
            }
        };
    }

    private static MiningDataPlane stubPlane(Path dataDir) {
        return new MiningDataPlane(null, null) {
            @Override
            public Path dataDir() {
                return dataDir;
            }
        };
    }
}
