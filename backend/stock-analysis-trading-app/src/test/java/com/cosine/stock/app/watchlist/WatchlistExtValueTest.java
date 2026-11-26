package com.cosine.stock.app.watchlist;

import com.cosine.stock.app.market.executor.ExtColumns;
import com.cosine.stock.app.market.executor.ExtEvaluationContext;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自选行扩展投影落格契约锁（M145）：数值通道优先、非数值回落原值（string 字段
 * 概念/行业上游 join 后 to_dicts 任意 dtype 直出，本仓此前只读数值通道整列丢成
 * null）；缺格/空白串落 null 但键恒在。
 */
class WatchlistExtValueTest {

    private static final LocalDate D1 = LocalDate.of(2026, 9, 8);

    @TempDir
    Path tempDir;

    private ExtEvaluationContext ctx() {
        return new ExtEvaluationContext(new ExtDataStore(tempDir.toString()));
    }

    @Test
    void stringFieldKeepsRawValue() {
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        store.writeConfig("gn_snap", Map.of("id", "gn_snap", "label", "概念",
                "mode", "snapshot", "fields", List.of(Map.of("name", "所属概念"))));
        store.writeSnapshotRows("gn_snap", List.of("symbol", "所属概念"), List.of(
                Map.of("symbol", "600519.SH", "所属概念", "白酒")));
        ExtEvaluationContext ctx = new ExtEvaluationContext(store);
        var snapshot = ctx.loadDisplay(null, Map.of(
                "gn_snap__所属概念", new ExtColumns.Target("gn_snap", "所属概念")));

        Map<String, Object> row = new LinkedHashMap<>();
        WatchlistEnrichedQryExe.putExtValue(row, "gn_snap__所属概念", snapshot, "600519.SH");
        assertThat(row.get("gn_snap__所属概念")).isEqualTo("白酒");
    }

    @Test
    void numericFieldStaysNumericEvenWhenStoredAsText() {
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        store.writeConfig("flow_ts", Map.of("id", "flow_ts", "label", "资金",
                "mode", "timeseries", "fields", List.of(Map.of("name", "净流入"))));
        store.writePartitionRows("flow_ts", D1.toString(), List.of("symbol", "净流入"), List.of(
                Map.of("symbol", "600519.SH", "净流入", "12.5")));
        ExtEvaluationContext ctx = new ExtEvaluationContext(store);
        var snapshot = ctx.loadDisplay(D1, Map.of(
                "flow_ts__净流入", new ExtColumns.Target("flow_ts", "净流入")));

        Map<String, Object> row = new LinkedHashMap<>();
        WatchlistEnrichedQryExe.putExtValue(row, "flow_ts__净流入", snapshot, "600519.SH");
        assertThat(row.get("flow_ts__净流入")).isEqualTo(12.5);
        assertThat(row.get("flow_ts__净流入")).isInstanceOf(Double.class);
    }

    @Test
    void missingSymbolKeepsKeyWithNull() {
        Map<String, Object> row = new LinkedHashMap<>();
        WatchlistEnrichedQryExe.putExtValue(row, "gn_snap__所属概念",
                ctx().loadDisplay(null, Map.of()), "000001.SZ");
        assertThat(row).containsKey("gn_snap__所属概念");
        assertThat(row.get("gn_snap__所属概念")).isNull();
    }

    @Test
    void blankStringCollapsesToNull() {
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        store.writeConfig("gn_snap", Map.of("id", "gn_snap", "label", "概念",
                "mode", "snapshot", "fields", List.of(Map.of("name", "所属概念"))));
        store.writeSnapshotRows("gn_snap", List.of("symbol", "所属概念"), List.of(
                Map.of("symbol", "600519.SH", "所属概念", "   ")));
        ExtEvaluationContext ctx = new ExtEvaluationContext(store);
        var snapshot = ctx.loadDisplay(null, Map.of(
                "gn_snap__所属概念", new ExtColumns.Target("gn_snap", "所属概念")));

        Map<String, Object> row = new LinkedHashMap<>();
        WatchlistEnrichedQryExe.putExtValue(row, "gn_snap__所属概念", snapshot, "600519.SH");
        assertThat(row.get("gn_snap__所属概念")).isNull();
    }
}
