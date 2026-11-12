package com.cosine.stock.app.paper;

import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 纯域规则锚（票02；上游 tests/test_paper_trading.py 的纯函数面对偶）：
 * 费用三件套 / 板别限幅 / 百股整手 / T+1 现算 / 结算价印时间闸。
 */
class PaperRulesTest {

    @Test
    void slippageDirectionAndFloor() {
        // 买向上滑、卖向下滑（对成交价不利方向）
        assertThat(PaperRules.applySlippage(10.0, "buy", 5.0)).isEqualTo(10.005);
        assertThat(PaperRules.applySlippage(10.0, "sell", 5.0)).isEqualTo(9.995);
        // 下限 0.01
        assertThat(PaperRules.applySlippage(0.0001, "sell", 5.0)).isEqualTo(0.01);
    }

    @Test
    void feeFloorsAndStampTaxSellOnly() {
        // 最低佣金 5 元
        assertThat(PaperRules.buyFee(100, 10.0, 0.00025)).isEqualTo(5.0);
        assertThat(PaperRules.buyFee(10000, 10.0, 0.00025)).isEqualTo(25.0);
        // 印花税仅卖出（buyFee 不含 stamp）
        assertThat(PaperRules.sellFee(100, 10.0, 0.00025, 0.001)).isEqualTo(6.0);
        assertThat(PaperRules.buyFee(100, 10.0, 0.00025)).isEqualTo(5.0);
    }

    @Test
    void boardLimitPct() {
        assertThat(PaperRules.limitPct("300001.SZ", "stock")).isEqualTo(0.20);
        assertThat(PaperRules.limitPct("301001.SZ", "stock")).isEqualTo(0.20);
        assertThat(PaperRules.limitPct("302001.SZ", "stock")).isEqualTo(0.20);
        assertThat(PaperRules.limitPct("688001.SH", "stock")).isEqualTo(0.20);
        assertThat(PaperRules.limitPct("689001.SH", "stock")).isEqualTo(0.20);
        assertThat(PaperRules.limitPct("430047.BJ", "stock")).isEqualTo(0.30);
        assertThat(PaperRules.limitPct("832000.BJ", "stock")).isEqualTo(0.30);
        assertThat(PaperRules.limitPct("870000.BJ", "stock")).isEqualTo(0.30);
        assertThat(PaperRules.limitPct("920000.BJ", "stock")).isEqualTo(0.30);
        assertThat(PaperRules.limitPct("600519.SH", "stock")).isEqualTo(0.10);
        assertThat(PaperRules.limitPct("510300.SH", "etf")).isEqualTo(0.10);
    }

    @Test
    void limitPricesDigits() {
        // 股票 2 位小数
        var stock = PaperRules.limitPrices(10.0, "600519.SH", "stock");
        assertThat(stock.up()).isEqualTo(11.0);
        assertThat(stock.down()).isEqualTo(9.0);
        // ETF 3 位小数（1.2345×1.1 = 1.35795 → 1.358）
        var etf = PaperRules.limitPrices(1.2345, "510300.SH", "etf");
        assertThat(etf.up()).isEqualTo(1.358);
        assertThat(etf.down()).isEqualTo(1.111);
    }

    @Test
    void assetTypeAndQtyNormalization() {
        assertThat(PaperRules.assetTypeOf("510300.SH")).isEqualTo("etf");
        assertThat(PaperRules.assetTypeOf("159915.SZ")).isEqualTo("etf");
        assertThat(PaperRules.assetTypeOf("600519.SH")).isEqualTo("stock");
        assertThat(PaperRules.assetTypeOf("000001.SZ")).isEqualTo("stock");
        assertThat(PaperRules.normalizeQty(250)).isEqualTo(200);
        assertThat(PaperRules.qtyFromAmount(200000, 1500)).isEqualTo(100);
        assertThat(PaperRules.qtyFromAmount(1000, 1500)).isZero();
        assertThat(PaperRules.qtyFromAmount(100000, 0)).isZero();
    }

    @Test
    void t1AvailableFromLotDates() {
        Map<String, Object> pos = new LinkedHashMap<>();
        pos.put("lots", List.of(
                newLot("2026-01-01", 100),
                newLot("2026-01-05", 200)));
        assertThat(PaperRules.availableOf(pos, "2026-01-06")).isEqualTo(300);
        assertThat(PaperRules.availableOf(pos, "2026-01-03")).isEqualTo(100);
        assertThat(PaperRules.availableOf(pos, "2026-01-01")).isZero();
        assertThat(PaperRules.availableOf(pos, null)).isEqualTo(300);
        assertThat(PaperRules.availableOf(null, "2026-01-06")).isZero();
    }

    @Test
    void placedAfterPriceTimeGates() {
        // next_open 价印 09:30
        assertThat(PaperRules.placedAfterPriceTime(order("next_open", "2026-03-02T09:31:00+08:00", null),
                "2026-03-02")).isTrue();
        assertThat(PaperRules.placedAfterPriceTime(order("next_open", "2026-03-02T09:00:00+08:00", null),
                "2026-03-02")).isFalse();
        // close/market 价印 15:00
        assertThat(PaperRules.placedAfterPriceTime(order("close", "2026-03-02T15:01:00+08:00", null),
                "2026-03-02")).isTrue();
        assertThat(PaperRules.placedAfterPriceTime(order("market", "2026-03-02T14:59:00+08:00", null),
                "2026-03-02")).isFalse();
        // 盘中排队按 queued_at（排队晚于开盘价打印 → 当日不成交）
        assertThat(PaperRules.placedAfterPriceTime(order("next_open", "2026-03-02T08:00:00+08:00",
                "2026-03-02T09:40:00+08:00"), "2026-03-02")).isTrue();
        // 非当日 / 无法解析 → false（不拦截，沿用原行为）
        assertThat(PaperRules.placedAfterPriceTime(order("close", "2026-03-01T16:00:00+08:00", null),
                "2026-03-02")).isFalse();
        assertThat(PaperRules.placedAfterPriceTime(order("close", "not-a-stamp", null),
                "2026-03-02")).isFalse();
        assertThat(PaperRules.placedAfterPriceTime(order("close", null, null),
                "2026-03-02")).isFalse();
        // UTC 时间戳换算北京墙钟（08:30 UTC = 16:30 北京 > 15:00 → 当日不成交）
        assertThat(PaperRules.placedAfterPriceTime(order("close", "2026-03-02T08:30:00+00:00", null),
                "2026-03-02")).isTrue();
    }

    @Test
    void roundingIsHalfEvenLikePythonRound() {
        // Python round 作用于二进制展开：2.675 的 double 是 2.674999… → 2.67；
        // 2.685 的展开略高于半点 → 2.69（权威值来自 Python 实测）
        assertThat(PaperRules.round(2.675, 2)).isEqualTo(2.67);
        assertThat(PaperRules.round(2.685, 2)).isEqualTo(2.69);
    }

    private static Map<String, Object> newLot(String date, int qty) {
        return new LinkedHashMap<>(Map.of("date", date, "qty", qty));
    }

    private static Map<String, Object> order(String type, String createdAt, String queuedAt) {
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("order_type", type);
        order.put("created_at", createdAt);
        order.put("queued_at", queuedAt);
        return order;
    }
}
