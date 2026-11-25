package com.cosine.stock.app.monitor;

import com.cosine.stock.app.market.executor.ExtEvaluationContext;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.monitor.AlertRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * alerts ext_columns 显示投影契约锁（M143，上游 api/alerts.py 同语义）：
 * {@code configId.fieldName} → {@code configId__fieldName} 输出键；as_of=null
 * 走 display 轨（最新分区，非严格 PIT）；坏 spec / 未知字段 / @time 时点 spec
 * 静默跳过；无 symbol 的批量变更事件不投影；缺值不落键（上游 .get(sym)=None 同义）。
 */
class AlertExeExtColumnsTest {

    private static final long USER_ID = 7L;
    private static final long NOW = Instant.parse("2026-11-25T10:00:00Z").toEpochMilli();

    @TempDir
    Path tempDir;

    /** 时序表：D1（旧）88.5 / D2（新）12.5——display 轨应取 D2。 */
    private ExtDataStore seedTimeseries() {
        ExtDataStore store = new ExtDataStore(tempDir.toString());
        store.writeConfig("flow_ts", Map.of(
                "id", "flow_ts", "label", "资金流", "mode", "timeseries",
                "fields", List.of(Map.of("name", "净流入", "dtype", "float"))));
        store.writePartitionRows("flow_ts", "2026-11-24",
                List.of("symbol", "净流入"),
                List.of(Map.of("symbol", "600519.SH", "净流入", "88.5")));
        store.writePartitionRows("flow_ts", "2026-11-25",
                List.of("symbol", "净流入"),
                List.of(Map.of("symbol", "600519.SH", "净流入", "12.5"),
                        Map.of("symbol", "000001.SZ", "净流入", "3.0")));
        return store;
    }

    /** snapshot 表：显示面允许（评估面才排除）。 */
    private ExtDataStore seedSnapshot(ExtDataStore store) {
        store.writeConfig("concept_snap", Map.of(
                "id", "concept_snap", "label", "概念", "mode", "snapshot",
                "fields", List.of(Map.of("name", "所属概念", "dtype", "string"))));
        store.writeSnapshotRows("concept_snap", List.of("symbol", "所属概念"),
                List.of(Map.of("symbol", "600519.SH", "所属概念", "白酒")));
        return store;
    }

    /** 固定 payload 的假仓储（绕开 DB：本测只验投影逻辑）。 */
    private static AlertRepository repository(List<AlertRepository.AlertRow> rows) {
        return new AlertRepository(null) {
            @Override
            public List<AlertRow> list(long userId, long cutoffTs, int limit,
                                       String source, String type) {
                return rows;
            }

            @Override
            public long count(long userId) {
                return rows.size();
            }
        };
    }

    private static AlertRepository.AlertRow row(long ts, String symbol, String name) {
        String payload = """
                {"ts":%d,"symbol":"%s","name":"%s","message":"MA金叉触发","price":1700.0}
                """.formatted(ts, symbol, name);
        return new AlertRepository.AlertRow(1L, ts, USER_ID, "r1", "signal", "signal", payload);
    }

    private AlertExe exe(ExtDataStore store, List<AlertRepository.AlertRow> rows) {
        return new AlertExe(repository(rows), null,
                new UserContextResolver(null) {
                    @Override
                    public long currentUserId() {
                        return USER_ID;
                    }
                },
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC),
                new ExtEvaluationContext(store));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> alertsOf(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("alerts");
    }

    @Test
    void projectsDisplayKeyFromLatestPartition() {
        ExtDataStore store = seedTimeseries();
        AlertExe exe = exe(store, List.of(row(NOW - 1000, "600519.SH", "贵州茅台")));
        Map<String, Object> body = exe.list(null, null, null, null, "flow_ts.净流入");
        Map<String, Object> alert = alertsOf(body).getFirst();
        // display 轨：最新分区（D2=12.5），不是 D1 的 88.5
        assertThat(alert.get("flow_ts__净流入")).isEqualTo(12.5);
        assertThat(alert.get("symbol")).isEqualTo("600519.SH");
    }

    @Test
    void multipleSpecsAndSnapshotTableProjectedTogether() {
        ExtDataStore store = seedSnapshot(seedTimeseries());
        AlertExe exe = exe(store, List.of(row(NOW - 1000, "600519.SH", "贵州茅台")));
        Map<String, Object> body = exe.list(null, null, null, null,
                "flow_ts.净流入,concept_snap.所属概念");
        Map<String, Object> alert = alertsOf(body).getFirst();
        assertThat(alert.get("flow_ts__净流入")).isEqualTo(12.5);
        // snapshot 表在显示面允许（评估面才排除）
        assertThat(alert).containsKey("concept_snap__所属概念");
    }

    @Test
    void missingValueDoesNotAddKey() {
        ExtDataStore store = seedTimeseries();
        AlertExe exe = exe(store, List.of(row(NOW - 1000, "999999.SZ", "不存在")));
        Map<String, Object> body = exe.list(null, null, null, null, "flow_ts.净流入");
        Map<String, Object> alert = alertsOf(body).getFirst();
        // 该标的无扩展值 → 不落键（上游 .get(sym) 缺席为 None 同义）
        assertThat(alert).doesNotContainKey("flow_ts__净流入");
        assertThat(alert.get("symbol")).isEqualTo("999999.SZ");
    }

    @Test
    void unknownFieldAndBadSpecSilentlySkipped() {
        ExtDataStore store = seedTimeseries();
        AlertExe exe = exe(store, List.of(row(NOW - 1000, "600519.SH", "贵州茅台")));
        // 未知字段 / 未知表 / 裸字段名 / @time spec → 全部静默跳过，主路径不失败
        Map<String, Object> body = exe.list(null, null, null, null,
                "flow_ts.幽灵列,ghost.净流入,裸字段,flow_ts.净流入@14:55");
        List<Map<String, Object>> alerts = alertsOf(body);
        assertThat(alerts).hasSize(1);
        assertThat(alerts.getFirst().keySet())
                .noneMatch(k -> k.contains("__"));
        assertThat(((Number) body.get("total")).longValue()).isEqualTo(1L);
    }

    @Test
    void blankOrAbsentExtColumnsLeavesRowsUntouched() {
        ExtDataStore store = seedTimeseries();
        AlertExe exe = exe(store, List.of(row(NOW - 1000, "600519.SH", "贵州茅台")));
        for (String spec : new String[]{null, "", "   "}) {
            Map<String, Object> alert = alertsOf(exe.list(null, null, null, null, spec)).getFirst();
            assertThat(alert).doesNotContainKey("flow_ts__净流入");
            assertThat(alert.get("message")).isEqualTo("MA金叉触发");
        }
    }

    @Test
    void batchEventsWithoutSymbolAreNotProjected() {
        ExtDataStore store = seedTimeseries();
        // 批量变更事件：symbol 空串（TSP 同语义）
        AlertExe exe = exe(store, List.of(row(NOW - 1000, "", "贵州茅台")));
        Map<String, Object> alert = alertsOf(exe.list(null, null, null, null,
                "flow_ts.净流入")).getFirst();
        assertThat(alert).doesNotContainKey("flow_ts__净流入");
    }

    @Test
    void originalContractKeysSurviveProjection() {
        ExtDataStore store = seedTimeseries();
        AlertExe exe = exe(store, List.of(row(NOW - 1000, "600519.SH", "贵州茅台")));
        Map<String, Object> alert = alertsOf(exe.list(null, null, null, null,
                "flow_ts.净流入")).getFirst();
        // 投影只追加键：既有契约键全在位
        assertThat(alert).containsKeys("ts", "symbol", "name", "message", "price", "rule_id");
    }

    @Test
    void noAlertsSkipsProjectionEntirely() {
        ExtDataStore store = seedTimeseries();
        AlertExe exe = exe(store, new ArrayList<>());
        Map<String, Object> body = exe.list(null, null, null, null, "flow_ts.净流入");
        assertThat(alertsOf(body)).isEmpty();
        assertThat(((Number) body.get("total")).longValue()).isEqualTo(0L);
    }
}
