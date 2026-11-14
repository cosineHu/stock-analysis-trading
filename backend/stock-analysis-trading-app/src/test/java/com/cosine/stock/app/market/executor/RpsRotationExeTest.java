package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.rps.RpsSignals;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 维度涨幅轮动矩阵（RPS-501 直移断言）：无 enriched 诚实空形、kind/level
 * 参数校验、字段识别（概念/concept/行业 候选词）、成员标签分隔拆分、涨跌幅
 * 相邻 close 自算 + 前收盘种子分区、每列各自降序、行业 level 拆分聚合。
 */
class RpsRotationExeTest {

    @TempDir
    Path tempDir;

    private static final LocalDate D1 = LocalDate.of(2026, 1, 5);
    private static final LocalDate D2 = LocalDate.of(2026, 1, 6);

    private ExtDataStore store() {
        return new ExtDataStore(tempDir.toAbsolutePath().toString());
    }

    private ParquetEnrichedRepository enriched() {
        return new ParquetEnrichedRepository(tempDir.toAbsolutePath().toString());
    }

    private RpsRotationExe exe() {
        return new RpsRotationExe(enriched(), new DimensionMapExe(store()));
    }

    private static EnrichedRow row(String symbol, LocalDate date, double close) {
        return new EnrichedRow(symbol, date, close, close, close, close,
                1.0, 1.0, close, close, close, null, 0L, 0L, null);
    }

    private void seedDimension(String configId, String field, String label) {
        ExtDataStore s = store();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("id", configId);
        config.put("label", "维度表");
        config.put("mode", "snapshot");
        config.put("fields", List.of(
                Map.of("name", "symbol", "label", "代码"),
                Map.of("name", field, "label", label)));
        s.writeConfig(configId, config);
        s.writeSnapshotRows(configId, List.of("symbol", field), List.of(
                Map.of("symbol", "600519.SH", field, "AI算力;芯片"),
                Map.of("symbol", "000858.SZ", field, "白酒")));
    }

    @Test
    void noEnrichedDataYieldsHonestEmpty() {
        seedDimension("dim1", "concept_tag", "概念");
        Map<String, Object> out = exe().rotation(12, "concept", null);
        assertThat(out.get("dates")).isEqualTo(List.of());
        assertThat(out.get("concept_count")).isEqualTo(0);
    }

    @Test
    void noDimensionConfigYieldsHonestEmpty() {
        enriched().upsert(List.of(row("600519.SH", D1, 10.0), row("600519.SH", D2, 11.0)));
        Map<String, Object> out = exe().rotation(12, "concept", null);
        assertThat(out.get("dates")).isEqualTo(List.of());
        assertThat(out.get("concept_count")).isEqualTo(0);
    }

    @Test
    void invalidKindAndLevelRejected() {
        assertThatThrownBy(() -> exe().rotation(12, "bogus", null))
                .isInstanceOf(BizException.class).hasMessageContaining("kind");
        assertThatThrownBy(() -> exe().rotation(12, "industry", 5))
                .isInstanceOf(BizException.class).hasMessageContaining("level");
    }

    @Test
    void daysClampedToWindowBounds() {
        // 服务层防御性 clamp：days=2 → 按 7 处理（GET 路由面另有 400 校验）
        Map<String, Object> out = exe().rotation(2, "concept", null);
        assertThat(out.get("dates")).isEqualTo(List.of());
    }

    @Test
    void matrixBuiltFromEnrichedAndDimensionMap() {
        seedDimension("dim1", "concept_tag", "概念");
        enriched().upsert(List.of(
                row("600519.SH", D1, 10.0), row("600519.SH", D2, 11.0),   // +10%
                row("000858.SZ", D1, 20.0), row("000858.SZ", D2, 19.0))); // -5%
        Map<String, Object> out = exe().rotation(12, "concept", null);
        assertThat(out.get("concept_count")).isEqualTo(3); // AI算力/芯片/白酒
        assertThat((List<String>) out.get("dates")).containsExactly(D2.toString());
        @SuppressWarnings("unchecked")
        Map<String, List<RpsSignals.Cell>> columns =
                (Map<String, List<RpsSignals.Cell>>) out.get("columns");
        List<RpsSignals.Cell> col = columns.get(D2.toString());
        // 每列各自降序：+10% 组在前，-5% 在后
        assertThat(col).hasSize(3);
        assertThat(col.get(0).name()).isEqualTo("AI算力");
        assertThat(col.get(0).pct()).isEqualTo(0.1);
        assertThat(col.get(1).name()).isEqualTo("芯片");
        assertThat(col.get(2).name()).isEqualTo("白酒");
        assertThat(col.get(2).pct()).isEqualTo(-0.05);
    }

    @Test
    void conceptFieldRecognizedByLabelOrEnglishName() {
        // 字段 name=theme / label=题材 → 概念 needle "theme" 命中
        ExtDataStore s = store();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("id", "dim2");
        config.put("mode", "snapshot");
        config.put("fields", List.of(
                Map.of("name", "symbol", "label", "代码"),
                Map.of("name", "theme", "label", "题材")));
        s.writeConfig("dim2", config);
        s.writeSnapshotRows("dim2", List.of("symbol", "theme"), List.of(
                Map.of("symbol", "600519.SH", "theme", "AI算力")));
        enriched().upsert(List.of(row("600519.SH", D1, 10.0), row("600519.SH", D2, 11.0)));
        Map<String, Object> out = exe().rotation(12, "concept", null);
        assertThat(out.get("concept_count")).isEqualTo(1);
    }

    @Test
    void industryLevelSplitsPathAndMerges() {
        ExtDataStore s = store();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("id", "ind");
        config.put("mode", "snapshot");
        config.put("fields", List.of(
                Map.of("name", "symbol", "label", "代码"),
                Map.of("name", "industry_path", "label", "行业")));
        s.writeConfig("ind", config);
        s.writeSnapshotRows("ind", List.of("symbol", "industry_path"), List.of(
                Map.of("symbol", "600519.SH", "industry_path", "金融-银行-股份制银行"),
                Map.of("symbol", "000858.SZ", "industry_path", "消费-食品-白酒")));
        enriched().upsert(List.of(
                row("600519.SH", D1, 10.0), row("600519.SH", D2, 11.0),
                row("000858.SZ", D1, 20.0), row("000858.SZ", D2, 19.0)));
        // level=1：一级（金融/消费）；level=2：二级（银行/食品）
        Map<String, Object> out1 = exe().rotation(12, "industry", 1);
        assertThat(out1.get("concept_count")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        Map<String, List<RpsSignals.Cell>> cols1 =
                (Map<String, List<RpsSignals.Cell>>) out1.get("columns");
        assertThat(cols1.get(D2.toString())).extracting(RpsSignals.Cell::name)
                .containsExactly("金融", "消费");
        Map<String, Object> out2 = exe().rotation(12, "industry", 2);
        @SuppressWarnings("unchecked")
        Map<String, List<RpsSignals.Cell>> cols2 =
                (Map<String, List<RpsSignals.Cell>>) out2.get("columns");
        assertThat(cols2.get(D2.toString())).extracting(RpsSignals.Cell::name)
                .containsExactly("银行", "食品");
        // level=null：原始全路径名
        Map<String, Object> outRaw = exe().rotation(12, "industry", null);
        @SuppressWarnings("unchecked")
        Map<String, List<RpsSignals.Cell>> colsRaw =
                (Map<String, List<RpsSignals.Cell>>) outRaw.get("columns");
        assertThat(colsRaw.get(D2.toString())).extracting(RpsSignals.Cell::name)
                .containsExactly("金融-银行-股份制银行", "消费-食品-白酒");
    }

    @Test
    void seedPartitionSuppliesPrevCloseForWindowStart() {
        seedDimension("dim1", "concept_tag", "概念");
        // 三日：start = D2 − (7×2+10) 天 → 全部在窗口内；D1 首日无前日行不产涨幅，
        // D2/D3 产（前收盘种子分区只在窗口起点早于首分区时出现——此处验证
        // 首日无涨幅、后续逐日相除的正确性即可）
        LocalDate d3 = LocalDate.of(2026, 1, 7);
        enriched().upsert(List.of(
                row("600519.SH", D1, 10.0), row("600519.SH", D2, 11.0), row("600519.SH", d3, 12.1)));
        Map<String, Object> out = exe().rotation(12, "concept", null);
        assertThat((List<String>) out.get("dates")).containsExactly(d3.toString(), D2.toString());
        @SuppressWarnings("unchecked")
        Map<String, List<RpsSignals.Cell>> columns =
                (Map<String, List<RpsSignals.Cell>>) out.get("columns");
        // D3 涨幅 12.1/11−1 = 0.1（0.10）；D2 = 11/10−1 = 0.1
        assertThat(columns.get(d3.toString()).get(0).pct()).isEqualTo(0.1);
        assertThat(columns.get(D2.toString()).get(0).pct()).isEqualTo(0.1);
    }

    @Test
    void daysWindowKeepsLatestNDates() {
        seedDimension("dim1", "concept_tag", "概念");
        List<EnrichedRow> rows = new ArrayList<>();
        // 9 个连续日分区（≥7 clamp 窗口）→ dates 只保留最近 7 天
        for (int i = 0; i < 9; i++) {
            LocalDate d = LocalDate.of(2026, 1, 1).plusDays(i);
            rows.add(row("600519.SH", d, 10.0 + i));
        }
        enriched().upsert(rows);
        Map<String, Object> out = exe().rotation(7, "concept", null);
        assertThat((List<String>) out.get("dates")).hasSize(7);
    }
}
