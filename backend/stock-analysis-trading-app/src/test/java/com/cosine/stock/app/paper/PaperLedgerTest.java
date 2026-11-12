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
