package com.cosine.stock.app.paper;

import com.cosine.stock.infrastructure.config.DataProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 账本核心锚（票03）：回放一致 / FIFO / 除权幂等 / 回合配对 / 统计 null 面 /
 * NAV 缺价按成本保守计 / 总览空形。
 */
class PaperLedgerTest {

    @TempDir
    Path dir;

    private PaperAccountStore store() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new PaperAccountStore(props);
    }

    private static Map<String, Object> fill(long seq, String date, String symbol,
                                            String side, int qty, double price, double fee) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("seq", seq);
        f.put("ts", date + "T15:00:00+08:00");
        f.put("date", date);
        f.put("order_id", "order_" + seq);
        f.put("symbol", symbol);
        f.put("asset_type", "stock");
        f.put("side", side);
        f.put("qty", qty);
        f.put("price", price);
        f.put("fee", fee);
        f.put("kind", "fill");
        return f;
    }

    @Test
    void replayCashAndWeightedAvgCost() {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        List<Map<String, Object>> fills = new ArrayList<>();
        fills.add(fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 5.0));
        fills.add(fill(2, "2026-03-03", "600519.SH", "buy", 100, 12.0, 5.0));
        fills.add(fill(3, "2026-03-04", "600519.SH", "sell", 100, 13.0, 6.0));
        var replay = ledger.replay(7, "default", fills);
        // 现金：1e6 - (1000+5) - (1200+5) + (1300-6) = 999084.0
        assertThat(replay.cash()).isEqualTo(999_084.0);
        var pos = replay.positions().get("600519.SH");
        // 均价：(1005 + 1205) / 200 = 11.05
        assertThat(((Number) pos.get("avg_cost")).doubleValue()).isEqualTo(11.05);
        assertThat(((Number) pos.get("qty")).doubleValue()).isEqualTo(100.0);
        assertThat(((List<?>) pos.get("lots"))).hasSize(1);
        assertThat(((Map<?, ?>) ((List<?>) pos.get("lots")).get(0)).get("date")).isEqualTo("2026-03-03");
    }

    @Test
    void corpActionMultipliesQtyAndDividesCostIdempotently() {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        List<Map<String, Object>> fills = new ArrayList<>();
        fills.add(fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 0.0));
        Map<String, Object> corp = new LinkedHashMap<>();
        corp.put("seq", 2L);
        corp.put("date", "2026-03-03");
        corp.put("symbol", "600519.SH");
        corp.put("side", "corp_action");
        corp.put("kind", "corp_action");
        corp.put("factor", 1.25);
        corp.put("qty_before", 100.0);
        corp.put("cost_before", 10.0);
        fills.add(corp);
        var replay = ledger.replay(7, "default", fills);
        var pos = replay.positions().get("600519.SH");
        assertThat(((Number) pos.get("qty")).doubleValue()).isEqualTo(125.0);
        assertThat(((Number) pos.get("avg_cost")).doubleValue()).isEqualTo(8.0);
        // 重放幂等：同一 fills 再放一遍结果一致（回放本身无副作用）
        var again = ledger.replay(7, "default", fills);
        assertThat(((Number) again.positions().get("600519.SH").get("qty")).doubleValue()).isEqualTo(125.0);
    }

    @Test
    void roundTripsFifoWithFeeInCostAndNetProceeds() {
        List<Map<String, Object>> fills = new ArrayList<>();
        fills.add(fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 5.0));
        fills.add(fill(2, "2026-03-03", "600519.SH", "buy", 100, 12.0, 5.0));
        fills.add(fill(3, "2026-03-05", "600519.SH", "sell", 150, 13.0, 6.0));
        var rounds = PaperLedger.roundTrips(fills);
        assertThat(rounds).hasSize(2);
        // 第一回合：先开批次 100@10（成本 1005）→ 卖 100 股，净单价 13-6/150=12.96
        var first = rounds.get(0);
        assertThat(first.get("qty")).isEqualTo(100);
        assertThat(((Number) first.get("pnl")).doubleValue()).isEqualTo(291.0);   // 1296 - 1005
        assertThat(first.get("open_date")).isEqualTo("2026-03-02");
        assertThat(first.get("close_date")).isEqualTo("2026-03-05");
        assertThat(first.get("holding_days")).isEqualTo(3);
        // 第二回合：剩余 50 股来自批次 2（成本 1205×50/100 = 602.5）
        var second = rounds.get(1);
        assertThat(second.get("qty")).isEqualTo(50);
        assertThat(((Number) second.get("pnl")).doubleValue()).isEqualTo(45.5);   // 648 - 602.5
        assertThat(second.get("open_date")).isEqualTo("2026-03-03");
    }

    @Test
    void recoveryReconcilesFillOrderCashAndPositionsBeforeAdvancingCheckpoint() throws Exception {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 10_000.0, 0, 0, 0, false);
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("id", "order_1");
        order.put("symbol", "600519.SH");
        order.put("asset_type", "stock");
        order.put("side", "buy");
        order.put("qty", 100);
        order.put("status", "pending");
        store.saveOrder(7, "default", order);
        store.appendFill(7, "default", fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 5.0));

        assertThat(ledger.recover(7, "default")).isTrue();

        assertThat(store.findOrder(7, "default", "order_1").orElseThrow())
                .containsEntry("status", "filled")
                .containsEntry("fill_price", 10.0)
                .containsEntry("fees", 5.0);
        var account = store.findAccount(7, "default").orElseThrow();
        assertThat(((Number) account.get("cash")).doubleValue()).isEqualTo(8_995.0);
        long checkpoint = ((Number) account.get("projected_fill_bytes")).longValue();
        assertThat(checkpoint).isEqualTo(java.nio.file.Files.size(
                dir.resolve("user_data/paper/7/accounts/default/fills.jsonl")));
        var positions = store.loadPositions(7, "default").orElseThrow();
        assertThat(((Number) ((Map<?, ?>) ((Map<?, ?>) positions.get("positions"))
                .get("600519.SH")).get("qty")).doubleValue()).isEqualTo(100.0);
        assertThat(ledger.recover(7, "default")).isFalse();
    }

    @Test
    void fillConflictingWithExistingOrderPreventsRecoveryCheckpointAdvance() throws Exception {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 10_000.0, 0, 0, 0, false);
        store.saveOrder(7, "default", Map.of("id", "order_1", "symbol", "600519.SH",
                "asset_type", "stock", "side", "buy", "qty", 100, "status", "pending"));
        store.saveOrder(7, "default", Map.of("id", "order_2", "symbol", "000001.SZ",
                "asset_type", "stock", "side", "buy", "qty", 100, "status", "pending"));
        Map<String, Object> firstFill = fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 5.0);
        firstFill.put("order_id", "order_1");
        store.appendFill(7, "default", firstFill);
        Map<String, Object> conflictingFill = fill(2, "2026-03-03", "600519.SH", "buy", 100, 11.0, 5.0);
        conflictingFill.put("order_id", "order_2");
        store.appendFill(7, "default", conflictingFill);

        assertThatThrownBy(() -> ledger.recover(7, "default"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("成交与订单信息不一致");
        assertThat(((Number) store.findAccount(7, "default").orElseThrow()
                .get("projected_fill_bytes")).longValue()).isZero();
        assertThat(store.findOrder(7, "default", "order_1").orElseThrow())
                .containsEntry("status", "pending");
    }

    @Test
    void damagedOrderPreventsRecoveryCheckpointAdvance() throws Exception {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 10_000.0, 0, 0, 0, false);
        Path orderFile = dir.resolve("user_data/paper/7/accounts/default/orders/order_1.json");
        java.nio.file.Files.createDirectories(orderFile.getParent());
        java.nio.file.Files.writeString(orderFile, "{broken");
        store.appendFill(7, "default", fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 5.0));

        assertThatThrownBy(() -> ledger.recover(7, "default"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("订单文件损坏");
        assertThat(((Number) store.findAccount(7, "default").orElseThrow()
                .get("projected_fill_bytes")).longValue()).isZero();
    }

    @Test
    void recoveryRepairsCorruptLotsEvenWhenQuantityAndAverageCostMatch() throws Exception {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 10_000.0, 0, 0, 0, false);
        store.appendFill(7, "default", fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 0.0));
        var correct = ledger.replay(7, "default", null).positions();
        Map<String, Object> damaged = new LinkedHashMap<>(correct.get("600519.SH"));
        damaged.put("lots", List.of(Map.of("date", "2020-01-01", "qty", 100)));
        store.savePositions(7, "default", Map.of("positions", Map.of("600519.SH", damaged)));
        var acc = store.findAccount(7, "default").orElseThrow();
        acc.put("projected_fill_bytes", java.nio.file.Files.size(
                dir.resolve("user_data/paper/7/accounts/default/fills.jsonl")));
        store.saveAccount(7, "default", acc);

        assertThat(ledger.recover(7, "default")).isTrue();
        Map<?, ?> positions = (Map<?, ?>) store.loadPositions(7, "default").orElseThrow().get("positions");
        Map<?, ?> pos = (Map<?, ?>) positions.get("600519.SH");
        assertThat(((Map<?, ?>) ((List<?>) pos.get("lots")).get(0)).get("date")).isEqualTo("2026-03-02");
    }

    @Test
    void missingLedgerWithFilledOrderEvidenceFailsClosed() {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 10_000.0, 0, 0, 0, false);
        store.saveOrder(7, "default", Map.of("id", "order_1", "status", "filled"));

        assertThatThrownBy(() -> ledger.recover(7, "default"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("账本为空");
    }

    @Test
    void statsNullFaceWithoutRoundsOrNav() {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 1.0, 0, 0, 0, false);
        var stats = ledger.stats(7, "default");
        assertThat(stats.get("rounds")).isEqualTo(0);
        assertThat(stats.get("win_rate")).isEqualTo(0.0);
        assertThat(stats.get("profit_loss_ratio")).isNull();     // 无亏损 → null 不补零
        assertThat(stats.get("max_drawdown")).isNull();          // 无净值 → null 不补零
    }

    @Test
    void maxDrawdownPeakToTrough() {
        assertThat(PaperLedger.maxDrawdown(List.of())).isNull();
        assertThat(PaperLedger.maxDrawdown(List.of(100.0))).isEqualTo(0.0);
        assertThat(PaperLedger.maxDrawdown(List.of(100.0, 120.0, 90.0, 110.0))).isEqualTo(0.25);
    }

    @Test
    void dailyNavFallsBackToAvgCostWhenPriceMissing() {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        store.createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        List<Map<String, Object>> fills = List.of(fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 0.0));
        ledger.replay(7, "default", fills);
        // 手工物化（positions.json 在位才能 dailyNav/overview 读到）
        store.savePositions(7, "default", Map.of("updated_at", "t", "positions",
                ledger.replay(7, "default", fills).positions()));
        // 无 priceMap、无行情缝（market=null 会 NPE？—— dailyNav(priceMap) 显式给定时跳过行情读取）
        var nav = ledger.dailyNav(7, "default", "2026-03-02", Map.of());
        assertThat(nav.get("cash")).isEqualTo(1_000_000.0);   // 账户 cash 未被 fillOrder 刷新（回放不回写账户）
        assertThat(nav.get("mv")).isEqualTo(1000.0);   // 缺行情按 avg_cost=10 计
        assertThat(nav.get("nav")).isEqualTo(1_001_000.0);
    }

    @Test
    void displayOverviewUsesRecentCloseButDailyNavKeepsRequestedDate() {
        PaperAccountStore store = store();
        PaperMarketData market = new PaperMarketData(null, null, null, null) {
            @Override
            public Map<String, Double> latestCloses(java.util.Set<String> symbols, String assetType) {
                assertThat(symbols).containsExactly("600519.SH");
                assertThat(assetType).isEqualTo("stock");
                return Map.of("600519.SH", 12.5);
            }

            @Override
            public java.util.Optional<double[]> dailyBar(String symbol, String assetType, java.time.LocalDate day) {
                return java.util.Optional.of(new double[]{9.0, 9.5});
            }
        };
        PaperLedger ledger = new PaperLedger(store, market);
        store.createAccount(7, "default", null, 1_000_000.0, 0, 0, 0, false);
        store.appendFill(7, "default", fill(1, "2026-03-02", "600519.SH", "buy", 100, 10.0, 0.0));
        ledger.materialize(7, "default");

        var overview = ledger.overview(7, "default", ledger.latestDisplayPrices(7, "default"), false);
        var holding = (Map<?, ?>) ((List<?>) overview.get("holdings")).get(0);
        assertThat(holding.get("last_price")).isEqualTo(12.5);
        assertThat(holding.get("market_value")).isEqualTo(1_250.0);
        assertThat(overview.get("estimating")).isEqualTo(false);

        var nav = ledger.dailyNav(7, "default", "2026-03-02", null);
        assertThat(nav.get("mv")).isEqualTo(950.0);
    }

    @Test
    void overviewEmptyShapeAndInitializedFlag() {
        PaperAccountStore store = store();
        PaperLedger ledger = new PaperLedger(store, null);
        var empty = ledger.overview(7, "default", null);
        assertThat(empty).containsOnlyKeys("initialized");
        assertThat(empty.get("initialized")).isEqualTo(false);
        store.createAccount(7, "default", "主账户", 1_000_000.0, 0, 0, 0, false);
        var ov = ledger.overview(7, "default", null);
        assertThat(ov.get("initialized")).isEqualTo(true);
        assertThat(ov.get("account_name")).isEqualTo("主账户");
        assertThat(ov.get("estimating")).isEqualTo(false);
        assertThat((List<?>) ov.get("holdings")).isEmpty();
        assertThat(ov.get("cash")).isEqualTo(1_000_000.0);
        assertThat(ov.get("total")).isEqualTo(1_000_000.0);
        assertThat(ov.get("total_pnl")).isEqualTo(0.0);
    }
}
