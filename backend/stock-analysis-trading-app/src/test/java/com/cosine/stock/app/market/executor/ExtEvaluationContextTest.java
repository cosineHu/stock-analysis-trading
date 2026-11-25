package com.cosine.stock.app.market.executor;

import com.cosine.stock.infrastructure.storage.market.ExtDataStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 扩展评估截面上下文契约锁（M140）：严格 PIT（分区恰为 as_of，无前填无回落
 * ——上游 frame 路径 join on [symbol,_ext_date] 同口径）与 display 宽松轨
 * （分区缺失回落最新、snapshot 表整表最新值）的刻意双轨；末行胜、非数值 NaN
 * 的折叠口径。
 */
class ExtEvaluationContextTest {

    private static final LocalDate D1 = LocalDate.of(2026, 7, 8);
    private static final LocalDate D2 = LocalDate.of(2026, 7, 9);

    @TempDir
    Path tempDir;

    private ExtDataStore storeWithTimeseries() {
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        store.writeConfig("flow_ts", Map.of("id", "flow_ts", "label", "净流入表",
                "mode", "timeseries",
                "fields", List.of(Map.of("name", "净流入"), Map.of("name", "note"))));
        return store;
    }

    private void writePartition(ExtDataStore store, String date, List<Map<String, Object>> rows) {
        store.writePartitionRows("flow_ts", date,
                List.of("symbol", "净流入", "note"), rows);
    }

    private ExtColumns.Target flowTarget() {
        return new ExtColumns.Target("flow_ts", "净流入");
    }

    @Test
    void strictLoadRequiresExactPartition() {
        ExtDataStore store = storeWithTimeseries();
        writePartition(store, D1.toString(), List.of(
                Map.of("symbol", "A.SZ", "净流入", "3.5", "note", "x"),
                Map.of("symbol", "B.SZ", "净流入", "1.0")));
        var ctx = new ExtEvaluationContext(store);
        var snapshot = ctx.load(D2, Map.of("ext_flow_ts_净流入", flowTarget()));
        // 分区不在 as_of → 全 NaN（无前填——评估面纪律）
        assertThat(snapshot.value("A.SZ", "ext_flow_ts_净流入")).isNaN();
        assertThat(snapshot.isEmpty()).isTrue();
        // 恰为分区日 → 有值
        var exact = ctx.load(D1, Map.of("ext_flow_ts_净流入", flowTarget()));
        assertThat(exact.value("A.SZ", "ext_flow_ts_净流入")).isEqualTo(3.5);
        assertThat(exact.value("B.SZ", "ext_flow_ts_净流入")).isEqualTo(1.0);
        assertThat(exact.isEmpty()).isFalse();
    }

    @Test
    void lastRowWinsAndNonNumericBecomesNaN() {
        ExtDataStore store = storeWithTimeseries();
        writePartition(store, D1.toString(), List.of(
                Map.of("symbol", "A.SZ", "净流入", "1.0"),
                Map.of("symbol", "A.SZ", "净流入", "2.5"),   // 同 symbol 多行 → 末行胜
                Map.of("symbol", "C.SZ", "净流入", "oops")));   // 非数值 → 缺格
        var ctx = new ExtEvaluationContext(store);
        var snapshot = ctx.load(D1, Map.of("ext_flow_ts_净流入", flowTarget()));
        assertThat(snapshot.value("A.SZ", "ext_flow_ts_净流入")).isEqualTo(2.5);
        assertThat(snapshot.value("C.SZ", "ext_flow_ts_净流入")).isNaN();
        assertThat(snapshot.value("missing.SZ", "ext_flow_ts_净流入")).isNaN();
    }

    @Test
    void displayLoadFallsBackToLatestPartition() {
        ExtDataStore store = storeWithTimeseries();
        writePartition(store, D1.toString(), List.of(
                Map.of("symbol", "A.SZ", "净流入", "1.0")));
        writePartition(store, D2.toString(), List.of(
                Map.of("symbol", "A.SZ", "净流入", "9.9")));
        var ctx = new ExtEvaluationContext(store);
        // 请求日无分区 → 回落最新分区（display 轨刻意宽松——上游 _load_ext_value_maps）
        var fallback = ctx.loadDisplay(D1.plusDays(10), Map.of("k", flowTarget()));
        assertThat(fallback.value("A.SZ", "k")).isEqualTo(9.9);
        // 请求日恰有分区 → 精确取该分区（不取更新分区——回放日显示不穿越）
        var exact = ctx.loadDisplay(D1, Map.of("k", flowTarget()));
        assertThat(exact.value("A.SZ", "k")).isEqualTo(1.0);
    }

    @Test
    void displayLoadIncludesSnapshotTablesLatestValues() {
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        store.writeConfig("gn_snap", Map.of("id", "gn_snap", "label", "概念表",
                "mode", "snapshot",
                "fields", List.of(Map.of("name", "score"))));
        store.writeSnapshotRows("gn_snap", List.of("symbol", "score"), List.of(
                Map.of("symbol", "A.SZ", "score", "7.5")));
        var ctx = new ExtEvaluationContext(store);
        var snapshot = ctx.loadDisplay(null,
                Map.of("gn_snap__score", new ExtColumns.Target("gn_snap", "score")));
        assertThat(snapshot.value("A.SZ", "gn_snap__score")).isEqualTo(7.5);
    }

    @Test
    void availableColumnsListsTimeseriesDeclaredFieldsOnly() {
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        store.writeConfig("flow_ts", Map.of("id", "flow_ts", "label", "t",
                "mode", "timeseries",
                "fields", List.of(Map.of("name", "净流入"))));
        store.writeConfig("gn_snap", Map.of("id", "gn_snap", "label", "s",
                "mode", "snapshot",
                "fields", List.of(Map.of("name", "所属概念"))));
        var ctx = new ExtEvaluationContext(store);
        // snapshot 表不进评估白名单（回看即未来函数——上游 numeric_timeseries 同纪律）
        assertThat(ctx.availableColumns()).containsExactly(
                ExtColumns.columnName("flow_ts", "净流入"));
        assertThat(ctx.specExists("gn_snap", "所属概念")).isTrue();
        assertThat(ctx.specExists("flow_ts", "不存在")).isFalse();
        assertThat(ctx.specExists("ghost", "x")).isFalse();
    }

    @Test
    void emptyLoadStaysZeroCost() {
        var ctx = new ExtEvaluationContext(storeWithTimeseries());
        assertThat(ctx.load(D1, Map.of()).isEmpty()).isTrue();
        assertThat(ctx.loadDisplay(D1, null).isEmpty()).isTrue();
    }

    @Test
    void displayTrackKeepsStringFieldRawValue() {
        // M143：显示面 string 字段（概念/行业）需原值——数值通道（value）只服务
        // 条件求值，rawValue 保留原类型供 alerts 类投影使用
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        store.writeConfig("gn_snap", Map.of("id", "gn_snap", "label", "概念",
                "mode", "snapshot",
                "fields", List.of(Map.of("name", "所属概念"))));
        store.writeSnapshotRows("gn_snap", List.of("symbol", "所属概念"),
                List.of(Map.of("symbol", "A.SZ", "所属概念", "半导体")));
        var ctx = new ExtEvaluationContext(store);
        var snapshot = ctx.loadDisplay(null,
                Map.of("gn_snap__所属概念", new ExtColumns.Target("gn_snap", "所属概念")));
        assertThat(snapshot.rawValue("A.SZ", "gn_snap__所属概念")).isEqualTo("半导体");
        // 非数值字符串在数值通道为 NaN（条件求值 fail-closed 口径不变）
        assertThat(snapshot.value("A.SZ", "gn_snap__所属概念")).isNaN();
        // 缺失格：rawValue null / value NaN
        assertThat(snapshot.rawValue("B.SZ", "gn_snap__所属概念")).isNull();
        assertThat(snapshot.value("B.SZ", "gn_snap__所属概念")).isNaN();
    }
}
