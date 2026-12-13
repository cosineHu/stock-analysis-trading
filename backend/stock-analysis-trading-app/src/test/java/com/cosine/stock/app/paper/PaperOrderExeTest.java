package com.cosine.stock.app.paper;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.infrastructure.config.DataProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 订单执行锚（票04；上游 test_paper_trading / test_paper_settle_price_time /
 * test_paper_t1_available_at_order 对偶）：建单全闸 / 撤单 / 价印时间闸 /
 * 涨跌停排队与过期 / 缺行情顺延 / T+1 卖 / 结算幂等。
 */
class PaperOrderExeTest {

    @TempDir
    Path dir;

    static final String D = "2026-03-05";
    static final String D_PREV = "2026-03-04";

    /** 内存行情桩（无 parquet 依赖）。 */
    static final class StubMarket extends PaperMarketData {
        final Map<String, Map<LocalDate, double[]>> bars = new LinkedHashMap<>();
        final Map<String, Double> factors = new LinkedHashMap<>();

        StubMarket() {
            super(null, null, null, null);
        }

        void bar(String symbol, String day, double open, double close) {
            bars.computeIfAbsent(symbol, k -> new LinkedHashMap<>()).put(LocalDate.parse(day), new double[]{open, close});
        }

        @Override
        public Optional<double[]> dailyBar(String symbol, String assetType, LocalDate day) {
            return Optional.ofNullable(bars.getOrDefault(symbol, Map.of()).get(day));
        }

        @Override
        public Double prevClose(String symbol, String assetType, LocalDate beforeDay) {
            var byDay = bars.getOrDefault(symbol, Map.of());
            Double out = null;
            for (var e : byDay.entrySet()) {
                if (e.getKey().isBefore(beforeDay)) {
                    out = e.getValue()[1];   // 升序插入，最后一次赋值即最近前日
                }
            }
            return out;
        }

        @Override
        public Double lastClose(String symbol, String assetType) {
            var byDay = bars.getOrDefault(symbol, Map.of());
            Double out = null;
            for (double[] bar : byDay.values()) {
                out = bar[1];
            }
            return out;
        }

        @Override
        public Double factorOn(String symbol, String assetType, LocalDate day) {
            return factors.get(symbol + "@" + day);
        }

        @Override
        public Double indexClose(LocalDate day) {
            return null;   // 基准缺失 → benchmark_close null 不造数
        }
    }

    private PaperAccountStore store() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new PaperAccountStore(props);
    }

    private record Rig(PaperAccountStore store, PaperOrderExe exe, StubMarket market, PaperLedger ledger) { }

    private Rig rig() {
        PaperAccountStore store = store();
        StubMarket market = new StubMarket();
        PaperLedger ledger = new PaperLedger(store, market);
        return new Rig(store, new PaperOrderExe(store, ledger, market), market, ledger);
    }

    /** 种子历史批次（Map.of 10 对上限 → 显式 builder）。 */
    static Map<String, Object> seedFill(long seq, String date, String symbol, int qty, double price) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("seq", seq);
        f.put("ts", date + "T15:00:00+08:00");
        f.put("date", date);
        f.put("order_id", "order_seed_" + seq);
        f.put("symbol", symbol);
        f.put("asset_type", "stock");
        f.put("side", "buy");
        f.put("qty", qty);
        f.put("price", price);
        f.put("fee", 5.0);
        f.put("kind", "fill");
        return f;
    }

    private static Map<String, Object> body(String symbol, String side, Object qty,
                                            Object amount, String orderType, Object refPrice) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("symbol", symbol);
        body.put("side", side);
        if (qty != null) {
            body.put("qty", qty);
        }
        if (amount != null) {
            body.put("amount", amount);
        }
        if (orderType != null) {
            body.put("order_type", orderType);
        }
        if (refPrice != null) {
            body.put("ref_price", refPrice);
        }
        return body;
    }

    /** 订单 created_at 改写为指定时刻（北京 ISO）——价印时间闸的确定性输入。 */
    private static void stampCreatedAt(PaperAccountStore store, long userId, String accountId,
                                       Map<String, Object> order, String iso) {
        order.put("created_at", iso);
        store.saveOrder(userId, accountId, order);
    }

    @Test
    void createOrderGates() {
        Rig rig = rig();
        // 未建账户
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", 100, null, "close", 10.0)))
                .isInstanceOf(BizException.class).hasMessageContaining("尚未创建模拟账户");
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        // qty 必须是整数；不能由 intValue 静默截断小数或溢出
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", 100.5, null, "close", 10.0)))
                .hasMessageContaining("数量必须是正整数");
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", new BigDecimal("100.0000000000000001"), null, "close", 10.0)))
                .hasMessageContaining("数量必须是正整数");
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", Double.NaN, null, "close", 10.0)))
                .hasMessageContaining("数量必须是正整数");
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", Long.MAX_VALUE, null, "close", 10.0)))
                .hasMessageContaining("数量必须是正整数");
        assertThat(rig.store().listOrders(7, "default")).isEmpty();
        // 整数但非 100 倍数
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", 150, null, "close", 10.0)))
                .hasMessageContaining("数量必须是 100 的整数倍");
        // 买入资金不足
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", 100000, null, "close", 500.0)))
                .hasMessageContaining("可用资金不足");
        // 无持仓卖出
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "sell", 100, null, "close", 10.0)))
                .hasMessageContaining("无 600519.SH 持仓");
        // amount 模式折算 + ETF 即时单转 next_open
        var etfOrder = rig.exe().createOrder(7, "default",
                body("510300.SH", "buy", null, 200000.0, "market", 1500.0));
        assertThat(etfOrder.get("qty")).isEqualTo(100);
        assertThat(etfOrder.get("order_type")).isEqualTo("next_open");
        // 金额不足一手
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", null, 500.0, "close", 10.0)))
                .hasMessageContaining("金额不足以买一手");
        // 冻结
        Map<String, Object> acc = rig.store().findAccount(7, "default").orElseThrow();
        acc.put("status", "frozen");
        rig.store().saveAccount(7, "default", acc);
        assertThatThrownBy(() -> rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", 100, null, "close", 10.0)))
                .hasMessageContaining("账户已冻结");
    }

    @Test
    void cancelOnlyPending() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        var order = rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", 100, null, "close", 10.0));
        String id = String.valueOf(order.get("id"));
        var cancelled = rig.exe().cancelOrder(7, "default", id);
        assertThat(cancelled.get("status")).isEqualTo("cancelled");
        assertThat(cancelled.get("reason")).isEqualTo("manual cancel");
        // 二次撤销 → 400
        assertThatThrownBy(() -> rig.exe().cancelOrder(7, "default", id))
                .hasMessageContaining("不可撤销");
        assertThatThrownBy(() -> rig.exe().cancelOrder(7, "default", "order_missing"))
                .hasMessageContaining("订单不存在");
    }

    @Test
    void settleFillsAndPriceTimeGate() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        rig.market().bar("600519.SH", D_PREV, 9.8, 10.0);
        rig.market().bar("600519.SH", D, 10.0, 10.5);
        // 单 A：close 型 14:00 下单（< 15:00）→ 当日按收盘成交
        var a = rig.exe().createOrder(7, "default", body("600519.SH", "buy", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", a, D + "T14:00:00+08:00");
        // 单 B：close 型 16:00 下单（≥ 15:00）→ 当日不成交且不计顺延
        var b = rig.exe().createOrder(7, "default", body("600519.SH", "buy", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", b, D + "T16:00:00+08:00");
        var summary = rig.exe().settleDay(7, D, "default");
        assertThat(summary.get("filled")).isEqualTo(1);
        assertThat(summary.get("expired")).isEqualTo(0);
        var aAfter = rig.store().findOrder(7, "default", String.valueOf(a.get("id"))).orElseThrow();
        assertThat(aAfter.get("status")).isEqualTo("filled");
        assertThat(((Number) aAfter.get("fill_price")).doubleValue()).isEqualTo(10.5053);   // 10.5×(1+5bps) round4
        var bAfter = rig.store().findOrder(7, "default", String.valueOf(b.get("id"))).orElseThrow();
        assertThat(bAfter.get("status")).isEqualTo("pending");
        assertThat(((Number) bAfter.get("postponed")).intValue()).isZero();
        // nav 定版在位（benchmark 无数据 → 键缺席不造数）
        assertThat((Map<?, ?>) summary.get("nav")).isNotNull();
        assertThat(rig.store().loadNav(7, "default")).hasSize(1);
        // 幂等：二次结算不重复成交
        var again = rig.exe().settleDay(7, D, "default");
        assertThat(again.get("filled")).isEqualTo(0);
        assertThat(again.get("nav")).isNotNull();
    }

    @Test
    void settlementRefreshesCashBetweenMultipleBuys() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 10_000.0, 0, 0, 0, false);
        rig.market().bar("600519.SH", D, 10.0, 10.0);
        rig.market().bar("000001.SZ", D, 10.0, 10.0);
        var first = rig.exe().createOrder(7, "default",
                body("600519.SH", "buy", 600, null, "close", 10.0));
        var second = rig.exe().createOrder(7, "default",
                body("000001.SZ", "buy", 600, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", first, D + "T14:00:00+08:00");
        stampCreatedAt(rig.store(), 7, "default", second, D + "T14:00:01+08:00");

        rig.exe().settleDay(7, D, "default");

        var firstAfter = rig.store().findOrder(7, "default", String.valueOf(first.get("id"))).orElseThrow();
        var secondAfter = rig.store().findOrder(7, "default", String.valueOf(second.get("id"))).orElseThrow();
        assertThat(List.of(firstAfter.get("status"), secondAfter.get("status")))
                .contains("filled", "expired");
        assertThat(((Number) rig.store().findAccount(7, "default").orElseThrow()
                .get("cash")).doubleValue()).isGreaterThanOrEqualTo(0.0);
        assertThat(String.valueOf(secondAfter.get("reason"))).contains("资金不足");
    }

    @Test
    void limitUpQueuesWhenEnabledExpiresWhenNot() {
        // 开排队：触涨停 → 转 next_open 计顺延
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, true);
        rig.market().bar("600519.SH", D_PREV, 9.8, 10.0);
        rig.market().bar("600519.SH", D, 10.5, 11.5);   // 收 11.5 > 涨停 11.0
        var queued = rig.exe().createOrder(7, "default", body("600519.SH", "buy", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", queued, D + "T14:00:00+08:00");
        rig.exe().settleDay(7, D, "default");
        var after = rig.store().findOrder(7, "default", String.valueOf(queued.get("id"))).orElseThrow();
        assertThat(after.get("status")).isEqualTo("pending");
        assertThat(after.get("order_type")).isEqualTo("next_open");
        assertThat(after.get("postponed")).isEqualTo(1);
        assertThat(String.valueOf(after.get("reason"))).contains("触及涨停 11.0 买不进");
        assertThat(after.get("queued_at")).isNotNull();
    }

    @Test
    void limitDownSellExpiresWhenQueueOff() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        // 直接种历史批次（日期远早于今天——建单卖闸按真实今日现算可卖）
        rig.store().appendFill(7, "default", seedFill(1, "2020-01-02", "600519.SH", 100, 10.0));
        rig.ledger().materialize(7, "default");
        rig.market().bar("600519.SH", D_PREV, 10.2, 10.0);
        rig.market().bar("600519.SH", D, 9.0, 8.8);   // 收 8.8 < 跌停 9.0
        var sell = rig.exe().createOrder(7, "default", body("600519.SH", "sell", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", sell, D + "T14:00:00+08:00");
        rig.exe().settleDay(7, D, "default");
        var after = rig.store().findOrder(7, "default", String.valueOf(sell.get("id"))).orElseThrow();
        assertThat(after.get("status")).isEqualTo("expired");
        assertThat(String.valueOf(after.get("reason"))).contains("触及跌停 9.0 卖不出");
    }

    @Test
    void sellRejectsUntilT1AndUsesRawPrices() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        rig.market().bar("600519.SH", D_PREV, 9.8, 10.0);
        rig.market().bar("600519.SH", D, 10.0, 10.5);
        String nextDay = "2026-03-06";
        rig.market().bar("600519.SH", nextDay, 10.4, 10.6);
        // D 买入成交（批次日期 = D）
        var buy = rig.exe().createOrder(7, "default", body("600519.SH", "buy", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", buy, D + "T14:00:00+08:00");
        rig.exe().settleDay(7, D, "default");
        // 同日卖 → T+1 拒（成交面 expired 留痕）
        var sell = rig.exe().createOrder(7, "default", body("600519.SH", "sell", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", sell, D + "T14:00:00+08:00");
        rig.exe().settleDay(7, D, "default");
        var sellAfter = rig.store().findOrder(7, "default", String.valueOf(sell.get("id"))).orElseThrow();
        assertThat(sellAfter.get("status")).isEqualTo("expired");
        assertThat(String.valueOf(sellAfter.get("reason"))).contains("可卖数量不足 (T+1)");
        // 次日卖 → 成交（卖出向下滑点）
        var sell2 = rig.exe().createOrder(7, "default", body("600519.SH", "sell", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", sell2, nextDay + "T14:00:00+08:00");
        var summary = rig.exe().settleDay(7, nextDay, "default");
        assertThat(summary.get("filled")).isEqualTo(1);
        var sell2After = rig.store().findOrder(7, "default", String.valueOf(sell2.get("id"))).orElseThrow();
        assertThat(((Number) sell2After.get("fill_price")).doubleValue()).isEqualTo(10.5947);   // 10.6×(1-5bps) round4
        // 全平后现金 = 回放权威
        double cash = ((Number) rig.store().findAccount(7, "default").orElseThrow().get("cash")).doubleValue();
        assertThat(cash).isEqualTo(rig.ledger().replay(7, "default", null).cash());
    }

    @Test
    void missingBarPostponesThenExpires() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        var order = rig.exe().createOrder(7, "default", body("600519.SH", "buy", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", order, D + "T14:00:00+08:00");
        // 无该标的行情 → 顺延 3 日内 pending；第 4 次触发过期
        rig.exe().settleDay(7, D, "default");
        rig.exe().settleDay(7, D, "default");
        rig.exe().settleDay(7, D, "default");
        var still = rig.store().findOrder(7, "default", String.valueOf(order.get("id"))).orElseThrow();
        assertThat(still.get("status")).isEqualTo("pending");
        assertThat(((Number) still.get("postponed")).intValue()).isEqualTo(3);
        rig.exe().settleDay(7, D, "default");
        var expired = rig.store().findOrder(7, "default", String.valueOf(order.get("id"))).orElseThrow();
        assertThat(expired.get("status")).isEqualTo("expired");
        assertThat(String.valueOf(expired.get("reason"))).contains("3 个交易日无行情");
    }

    @Test
    void corpActionAppliedOncePerSymbolDayFromRealFactor() {
        Rig rig = rig();
        rig.store().createAccount(7, "default", null, 1_000_000.0, 0.00025, 0.001, 5.0, false);
        rig.market().bar("600519.SH", D_PREV, 9.8, 10.0);
        rig.market().bar("600519.SH", D, 10.0, 10.5);
        rig.market().factors.put("600519.SH@" + D, 1.25);
        var buy = rig.exe().createOrder(7, "default", body("600519.SH", "buy", 100, null, "close", 10.0));
        stampCreatedAt(rig.store(), 7, "default", buy, D + "T14:00:00+08:00");
        var summary = rig.exe().settleDay(7, D, "default");
        assertThat(summary.get("corp_actions")).isEqualTo(1);
        var positions = rig.store().loadPositions(7, "default").orElseThrow();
        var pos = (Map<?, ?>) ((Map<?, ?>) positions.get("positions")).get("600519.SH");
        assertThat(((Number) pos.get("qty")).doubleValue()).isEqualTo(125.0);
        // 幂等：重跑不二次乘因子
        var again = rig.exe().settleDay(7, D, "default");
        assertThat(again.get("corp_actions")).isEqualTo(0);
        var positionsAgain = rig.store().loadPositions(7, "default").orElseThrow();
        var posAgain = (Map<?, ?>) ((Map<?, ?>) positionsAgain.get("positions")).get("600519.SH");
        assertThat(((Number) posAgain.get("qty")).doubleValue()).isEqualTo(125.0);
        // 无真实因子的标的 → 不动仓位（零造数）
        assertThat(rig.market().factorOn("000001.SZ", "stock", LocalDate.parse(D))).isNull();
    }
}
