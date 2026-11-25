package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 回测扩展数据执行面契约锁（M142）：个股级严格 PIT（分区恰为决策日，缺席
 * fail-closed false）+ 市场级上一交易日分区（缺席 loud，上游 covered 判定同
 * 语义）+ dtype 通道（数值 7 op / 字符串 == != contains）+ 装门期语义校验
 * （表/字段/dtype/阈值 loud）+ 未知扩展列 loud（ExtRunIndex.value 缝）。
 */
class BacktestExtFilterExeTest {

    private static final LocalDate D1 = LocalDate.of(2025, 6, 2);
    private static final LocalDate D2 = LocalDate.of(2025, 6, 3);
    private static final LocalDate D3 = LocalDate.of(2025, 6, 4);
    private static final LocalDate D4 = LocalDate.of(2025, 6, 5);

    @TempDir
    Path tempDir;

    private ExtDataStore store() {
        return new ExtDataStore(tempDir.toString());
    }

    /** 个股级时序表：净流入(float) + 板块(string)；D2/D3 两分区。 */
    private ExtDataStore seedStockTable() {
        ExtDataStore store = store();
        store.writeConfig("flow_ts", Map.of(
                "id", "flow_ts", "label", "资金流", "mode", "timeseries",
                "fields", List.of(
                        Map.of("name", "净流入", "dtype", "float", "label", "净流入"),
                        Map.of("name", "板块", "dtype", "string", "label", "板块"))));
        store.writePartitionRows("flow_ts", D2.toString(),
                List.of("symbol", "净流入", "板块"),
                List.of(
                        Map.of("symbol", "A.SZ", "净流入", "88.5", "板块", "半导体"),
                        Map.of("symbol", "B.SZ", "净流入", "5.0", "板块", "消费")));
        store.writePartitionRows("flow_ts", D3.toString(),
                List.of("symbol", "净流入", "板块"),
                List.of(
                        Map.of("symbol", "A.SZ", "净流入", "12.5", "板块", "半导体"),
                        Map.of("symbol", "B.SZ", "净流入", "", "板块", "")));
        return store;
    }

    /** 市场级时序表（无 symbol 列）：北向(float)；仅 D2 分区。 */
    private ExtDataStore seedMarketTable(ExtDataStore store) {
        store.writeConfig("mkt_north", Map.of(
                "id", "mkt_north", "label", "北向资金", "mode", "timeseries",
                "market_level", true,
                "fields", List.of(Map.of("name", "净买入", "dtype", "float", "label", "净买入"))));
        store.writePartitionRows("mkt_north", D2.toString(),
                List.of("净买入"), List.of(Map.of("净买入", "100.0")));
        // D3/D4 分区（值 40 < 阈值 100）：让「区间内分区在、上一交易日分区也在」
        // 的否决面可测（D4 的上一交易日 D3 有数据但不满足阈值 → 否决而非 loud）
        store.writePartitionRows("mkt_north", D3.toString(),
                List.of("净买入"), List.of(Map.of("净买入", "40.0")));
        store.writePartitionRows("mkt_north", D4.toString(),
                List.of("净买入"), List.of(Map.of("净买入", "40.0")));
        return store;
    }

    private BacktestEntryFilters.EntryFilters filters(String json) {
        return BacktestEntryFilters.parse(json);
    }

    /** 面板交易日轴：含正式区间前的预热日 P0（真实回测面板 LOOKBACK_DAYS 同职能）。 */
    private static final LocalDate P0 = D1.minusDays(1);

    private TreeSet<LocalDate> axis() {
        return new TreeSet<>(List.of(P0, D1, D2, D3, D4));
    }

    // ── 个股级：严格 PIT + fail-closed ──────────────────────────────

    @Test
    void stockRulePassesOnlyOnExactPartitionDay() {
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        var gate = exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"净流入","op":">","value":"50"}]}
                """), axis(), D1, D4);
        // D2 分区：A.SZ=88.5 命中 / B.SZ=5.0 不命中
        assertThat(gate.allows("A.SZ", D2)).isTrue();
        assertThat(gate.allows("B.SZ", D2)).isFalse();
        // D3 分区：A.SZ=12.5 不再命中（严格 PIT——不回落不前填）
        assertThat(gate.allows("A.SZ", D3)).isFalse();
        // D4 无分区 → fail-closed false（缺席不 loud，个股级口径）
        assertThat(gate.allows("A.SZ", D4)).isFalse();
        // D1 分区缺席 → false
        assertThat(gate.allows("A.SZ", D1)).isFalse();
    }

    @Test
    void numericOperatorsCompareParsedValue() {
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        var gate = exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"净流入","op":"<=","value":"12.5"}]}
                """), axis(), D1, D4);
        assertThat(gate.allows("A.SZ", D3)).isTrue();    // 12.5 <= 12.5
        assertThat(gate.allows("B.SZ", D2)).isTrue();    // 5.0 <= 12.5
        // 空串格（D3 B.SZ）→ 缺失 fail-closed false
        assertThat(gate.allows("B.SZ", D3)).isFalse();
    }

    @Test
    void stringChannelEqualityAndContains() {
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        var contains = exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"板块","op":"contains","value":"导体"}]}
                """), axis(), D1, D4);
        assertThat(contains.allows("A.SZ", D2)).isTrue();
        assertThat(contains.allows("B.SZ", D2)).isFalse();
        var equals = exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"板块","op":"==","value":"消费"}]}
                """), axis(), D1, D4);
        assertThat(equals.allows("B.SZ", D2)).isTrue();
        assertThat(equals.allows("A.SZ", D2)).isFalse();
        var notEquals = exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"板块","op":"!=","value":"消费"}]}
                """), axis(), D1, D4);
        assertThat(notEquals.allows("A.SZ", D2)).isTrue();
        // 空板块格 → != 恒 false（缺失不命中）
        assertThat(notEquals.allows("B.SZ", D3)).isFalse();
    }

    // ── 市场级：上一交易日分区 + 缺席 loud ──────────────────────────

    @Test
    void marketRuleReadsPreviousTradingDayPartition() {
        ExtDataStore store = seedMarketTable(store());
        BacktestExtFilterExe exe = new BacktestExtFilterExe(store);
        // 市场级全域预评估（上游 dates.filter(formal) 同口径）：装门期即暴露，
        // 按日期升序首个缺失即 loud——区间首日 D1 的上一交易日 P0 无分区
        assertThatThrownBy(() -> exe.gate(filters("""
                {"market":[{"table_id":"mkt_north","field":"净买入","op":">=","value":"100"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("缺少")
                .hasMessageContaining("2025-06-01");
        // 后段缺失同样暴露（正式区间 [D2, D4]：D2→P0 缺，首个 loud 即 P0；
        // 若只评估有候选日的行级实现会静默放过——这正是本批对齐上游的动机）
        assertThatThrownBy(() -> exe.gate(filters("""
                {"market":[{"table_id":"mkt_north","field":"净买入","op":">=","value":"100"}]}
                """), axis(), D2, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("缺少");
        // 轴无预热段且区间首日=轴首日（D2 有分区，故非「无历史数据」）→
        // 无上一交易日 → loud（上游 calendar previous_date 缺失同文案）
        assertThatThrownBy(() -> exe.gate(filters("""
                {"market":[{"table_id":"mkt_north","field":"净买入","op":">=","value":"100"}]}
                """), new TreeSet<>(List.of(D2, D3, D4)), D2, D2))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("市场交易日历缺少");
        // 正式区间只覆盖 D3（上一交易日 D2=100 命中）→ 装门成功且放行
        var narrow = exe.gate(filters("""
                {"market":[{"table_id":"mkt_north","field":"净买入","op":">=","value":"100"}]}
                """), axis(), D3, D3);
        assertThat(narrow.allows("A.SZ", D3)).isTrue();
        // 区间 [D4,D4]：上一交易日 D3=40 < 100 → 市场级否决（数据在而不满足）
        var veto = exe.gate(filters("""
                {"market":[{"table_id":"mkt_north","field":"净买入","op":">=","value":"100"}]}
                """), axis(), D4, D4);
        assertThat(veto.allows("A.SZ", D4)).isFalse();
    }

    @Test
    void tableWithoutPartitionsInWindowRejected() {
        // 上游 frame.is_empty() → 「在回测区间内没有历史数据」（静默全 false 更难排查）
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        // 表有 D2/D3 分区，但正式区间 [D4, D4] 内零分区 → loud
        assertThatThrownBy(() -> exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"净流入","op":">","value":"1"}]}
                """), axis(), D4, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("在回测区间内没有历史数据");
    }

    // ── 装门期语义校验（loud） ──────────────────────────────────────

    @Test
    void unknownTableRejected() {
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        assertThatThrownBy(() -> exe.gate(filters("""
                {"stocks":[{"table_id":"ghost_ts","field":"净流入","op":">","value":"1"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不可用");
    }

    @Test
    void channelMismatchRejected() {
        ExtDataStore store = seedMarketTable(store());
        BacktestExtFilterExe exe = new BacktestExtFilterExe(store);
        // 市场级表用于个股通道 → 不可用
        assertThatThrownBy(() -> exe.gate(filters("""
                {"stocks":[{"table_id":"mkt_north","field":"净买入","op":">","value":"1"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不可用");
        // 个股级表用于市场通道 → 不可用
        assertThatThrownBy(() -> exe.gate(filters("""
                {"market":[{"table_id":"flow_ts","field":"净流入","op":">","value":"1"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不可用");
    }

    @Test
    void undeclaredFieldRejected() {
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        assertThatThrownBy(() -> exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"幽灵列","op":">","value":"1"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("没有可用历史数据");
    }

    @Test
    void dtypeOperatorMismatchRejected() {
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        // 字符串字段配数值 op → 文本字段专属文案
        assertThatThrownBy(() -> exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"板块","op":">","value":"1"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请选择等于、不等于或包含");
        // 数值字段配 contains → 不支持
        assertThatThrownBy(() -> exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"净流入","op":"contains","value":"1"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不支持所选比较方式");
    }

    @Test
    void numericThresholdMustBeFinite() {
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        assertThatThrownBy(() -> exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"净流入","op":">","value":"abc"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("需要有效数值");
        assertThatThrownBy(() -> exe.gate(filters("""
                {"stocks":[{"table_id":"flow_ts","field":"净流入","op":">","value":"Infinity"}]}
                """), axis(), D1, D4))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("需要有限数值");
    }

    // ── ExtRunIndex 值源（overlay / csg_ 缝） ───────────────────────

    @Test
    void indexValueStrictPitPerSymbolPerDay() {
        BacktestExtFilterExe exe = new BacktestExtFilterExe(seedStockTable());
        BacktestExtFilterExe.ExtRunIndex index = exe.index();
        assertThat(index.value("ext_flow_ts_净流入", "A.SZ", D2)).isEqualTo(88.5);
        assertThat(index.value("ext_flow_ts_净流入", "A.SZ", D3)).isEqualTo(12.5);
        assertThat(index.value("ext_flow_ts_净流入", "B.SZ", D3)).isNaN();   // 空串格
        assertThat(index.value("ext_flow_ts_净流入", "A.SZ", D4)).isNaN();  // 分区缺席
        assertThat(index.value("ext_flow_ts_净流入", "C.SZ", D2)).isNaN();  // 标的缺席
        // 中文列名合成 + 未知列 loud（静默 NaN = 悄悄放宽条件）
        assertThatThrownBy(() -> index.value("ext_ghost_x", "A.SZ", D2))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("扩展字段数据不可用");
    }

    @Test
    void marketLevelTableYieldsNanForSymbolLookup() {
        ExtDataStore store = seedMarketTable(store());
        BacktestExtFilterExe exe = new BacktestExtFilterExe(store);
        BacktestExtFilterExe.ExtRunIndex index = exe.index();
        // 市场级表无 symbol 列：标的截面取值不适用 → NaN（不进 csg_/overlay 数值缝）
        assertThat(index.value("ext_mkt_north_净买入", "A.SZ", D2)).isNaN();
    }
}
