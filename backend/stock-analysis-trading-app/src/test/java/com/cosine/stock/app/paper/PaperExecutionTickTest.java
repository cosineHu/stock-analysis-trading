package com.cosine.stock.app.paper;

import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.infrastructure.config.DataProperties;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * tick 面锚（票03/04）：风控阈值表（最高阈值优先）/ max_hold 交易日口径 /
 * 扇出数学（reserved 进 cap、fee-margin qty）/ token 重启安全去重 /
 * exits 先存后提交。
 */
class PaperExecutionTickTest {

    @TempDir
    Path dir;

    // ── risk_reason 阈值表（上游 test 表 :443-468 对偶） ──

    @Test
    void riskReasonHighestThresholdWins() {
        Map<String, Object> full = Map.of(
                "stop_loss", 0.10, "take_profit", 0.20,
                "trailing_stop", 0.06,
                "trailing_take_profit_activate", 0.10,
                "trailing_take_profit_drawdown", 0.05);
        double entry = 100.0;
        // 止损 90；trail(peak=100)×0.94=94；tp 需 peak≥110；take 120
        // price 89 → 最高阈值 94 → trailing_stop
        assertThat(PaperExecutionTickExe.riskReason(full, entry, 100.0, 89.0)).isEqualTo("trailing_stop");
        // peak=120: tp 阈值=120×0.95=114 > trail 112.8 > stop 90 → price 113 触发 tp
        assertThat(PaperExecutionTickExe.riskReason(full, entry, 120.0, 113.0))
                .isEqualTo("trailing_take_profit");
        // 止盈：price 121 ≥ 120
        assertThat(PaperExecutionTickExe.riskReason(full, entry, 120.0, 121.0)).isEqualTo("take_profit");
        // 不触发区间
        assertThat(PaperExecutionTickExe.riskReason(full, entry, 105.0, 100.0)).isNull();
        // 单字段：stop_loss 直触
        assertThat(PaperExecutionTickExe.riskReason(Map.of("stop_loss", 0.1), entry, 100.0, 90.0))
                .isEqualTo("stop_loss");
    }

    @Test
    void holdingDaysCountsTradingBarsStrictlyAfterStart() {
        List<LocalDate> dates = List.of(
                LocalDate.parse("2026-03-25"), LocalDate.parse("2026-03-26"),
                LocalDate.parse("2026-03-27"), LocalDate.parse("2026-03-28"));
        // 26 日买入 → 27、28 两个交易日之后 = 2（不足 max_hold=3 不强平）
        assertThat(PaperExecutionTickExe.holdingDays(dates, "2026-03-26", "2026-03-28")).isEqualTo(2);
        assertThat(PaperExecutionTickExe.holdingDays(dates, "2026-03-25", "2026-03-28")).isEqualTo(3);
        assertThat(PaperExecutionTickExe.holdingDays(dates, "2026-03-28", "2026-03-28")).isZero();
    }

    // ── 扇出数学 + token 幂等（store 驱动，无 screener 依赖） ──

    private record Rig(PaperAccountStore accounts, PaperExecutionStore store,
                       PaperExecutionSnapshotExe snapshots, PaperExecutionServiceExe service,
                       PaperExecutionTickExe tick, PaperLedger ledger, String strategyId) { }

    private Rig rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        PaperAccountStore accounts = new PaperAccountStore(props);
        PaperExecutionStore store = new PaperExecutionStore(props);
        PaperExecutionSnapshotExe snapshots =
                new PaperExecutionSnapshotExe(PaperExecutionBindTest.StrategyRegistryHolder.registry(),
                new CompositeStrategyStore(props));
        PaperLedger ledger = new PaperLedger(accounts, null);
        PaperOrderExe orders = new PaperOrderExe(accounts, ledger, null);
        PaperAutoRuleExe autoRules = new PaperAutoRuleExe(accounts, orders, ledger);
        PaperExecutionServiceExe service =
                new PaperExecutionServiceExe(store, snapshots, accounts, autoRules);
        PaperExecutionTickExe tick = new PaperExecutionTickExe(store, snapshots, service, accounts,
                orders, ledger, PaperExecutionBindTest.StrategyRegistryHolder.registry(),
                new CompositeStrategyStore(props), null, null, null, null);
        String strategyId = PaperExecutionBindTest.StrategyRegistryHolder.registry().all().get(0).id();
        return new Rig(accounts, store, snapshots, service, tick, ledger, strategyId);
    }

    private Map<String, Object> bindAccount(Rig rig, String accountId,
                                            Map<String, Object> configExtra) {
        rig.accounts().createAccount(7, accountId, null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        Map<String, Object> source = new LinkedHashMap<>();
        if (configExtra != null) {
            Map<String, Object> config = new LinkedHashMap<>(configExtra);
            config.putIfAbsent("strategy_id", rig.strategyId());
            source.put("config", config);
        } else {
            source.put("strategy_id", rig.strategyId());
        }
        var preview = rig.service().preview(7, accountId, source);
        return rig.service().bind(7, accountId, source,
                String.valueOf(preview.get("revision")), true);
    }

    @Test
    void fanOutRespectsReservedPendingBuysAndCaps() {
        Rig rig = rig();
        // max_positions=2、敞口 0.5、快照本金 1e6 → 预算上限 5e5（上游 reserved 测试对偶）
        var binding = bindAccount(rig, "exec1", Map.of(
                "max_positions", 2, "max_exposure_pct", 0.5));
        String revision = String.valueOf(binding.get("revision"));
        // 手种一张 pending 买入单（占槽 + 占现金）
        rig.accounts().saveOrder(7, "exec1", Map.of(
                "id", "order_pending1", "created_at", "2026-01-01T09:00:00+08:00",
                "status", "pending", "symbol", "000001.SZ", "side", "buy",
                "qty", 10000, "ref_price", 30.0, "source", "manual"));
        // 构造当日信号结果：3 个入场标的（raw 价 10 元）——槽位只剩 1
        var result = new PaperExecutionTickExe.SignalResult(
                new LinkedHashMap<>(Map.of(
                        "600000.SH", 1.0, "600519.SH", 2.0, "601318.SH", 3.0)),
                Set.of(),
                new TreeMap<>(Map.of(
                        "600000.SH", 10.0, "600519.SH", 10.0, "601318.SH", 10.0)));
        var state = rig.store().load(7, "exec1").orElseThrow();
        var acc = rig.accounts().findAccount(7, "exec1").orElseThrow();
        rig.tick().dailyOrders(7, "exec1", state, acc, result, "2026-03-05");
        // 只下 1 张新单（slots = 2 - 1 pending）
        long execBuys = rig.accounts().listOrders(7, "exec1").stream()
                .filter(o -> "buy".equals(o.get("side"))
                        && String.valueOf(o.get("source")).startsWith("strategy-exec:"))
                .count();
        assertThat(execBuys).isEqualTo(1);
        // 单笔预算 ≤ 目标槽位（equity 1e6×0.5/2 = 250000）+ 佣金裕量 → qty ≤ 24700@10
        var newOrder = rig.accounts().listOrders(7, "exec1").stream()
                .filter(o -> "600000.SH".equals(o.get("symbol"))
                        || "600519.SH".equals(o.get("symbol")) || "601318.SH".equals(o.get("symbol")))
                .findFirst().orElseThrow();
        int qty = ((Number) newOrder.get("qty")).intValue();
        assertThat(qty).isLessThanOrEqualTo(24700);
        assertThat(qty % 100).isZero();
        assertThat(revision).hasSize(64);
        // token 幂等：同 revision/day/symbol/side/reason 再提交 → 无新单
        String source1 = String.valueOf(newOrder.get("source"));
        rig.tick().submit(7, "exec1", state, String.valueOf(newOrder.get("symbol")), "buy",
                qty, "next_open", 10.0, "2026-03-05", "signal");
        long after = rig.accounts().listOrders(7, "exec1").stream()
                .filter(o -> String.valueOf(o.get("source")).startsWith("strategy-exec:"))
                .count();
        assertThat(after).isEqualTo(1);   // token 去重：重复提交不产生新单
        assertThat(source1).startsWith("strategy-exec:").contains(":signal");
    }

    @Test
    void exitIntentSavedBeforeSubmitAndSellUsesNextOpen() {
        Rig rig = rig();
        var binding = bindAccount(rig, "exec1", null);
        // 种历史持仓（T+1 可卖）+ 当日 exit 信号
        rig.accounts().appendFill(7, "exec1",
                PaperOrderExeTest.seedFill(1, "2020-01-02", "600519.SH", 200, 10.0));
        rig.ledger().materialize(7, "exec1");
        var result = new PaperExecutionTickExe.SignalResult(
                new LinkedHashMap<>(), Set.of("600519.SH"),
                Map.of("600519.SH", 11.0));
        var state = rig.store().load(7, "exec1").orElseThrow();
        var acc = rig.accounts().findAccount(7, "exec1").orElseThrow();
        rig.tick().dailyOrders(7, "exec1", state, acc, result, "2026-03-05");
        // 卖单已建（next_open）且意图已消费/保留
        var sells = rig.accounts().listOrders(7, "exec1").stream()
                .filter(o -> "sell".equals(o.get("side"))).toList();
        assertThat(sells).hasSize(1);
        assertThat(sells.get(0).get("order_type")).isEqualTo("next_open");
        assertThat(sells.get(0).get("qty")).isEqualTo(200);   // 全平
        assertThat(String.valueOf(sells.get(0).get("source"))).contains(":signal");
        // 幂等：同日再扇出不重复卖
        rig.tick().dailyOrders(7, "exec1", state, acc, result, "2026-03-05");
        assertThat(rig.accounts().listOrders(7, "exec1").stream()
                .filter(o -> "sell".equals(o.get("side"))).count()).isEqualTo(1);
    }
}
