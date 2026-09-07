package com.cosine.stock.testfix;

import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票01 实逻辑 golden：M1 前复权计算器（票14）对拍 TSP 真实 enriched 产物。
 *
 * <p>被测管道：seed 原始日K（未复权）+ adj_factor 切片 →
 * {@link ForwardAdjustmentCalculator#forwardAdjust}（调整 OHLC）→
 * 与 TSP compute_enriched 落盘的 15 列切片逐列比对：
 * open/high/low/close（前复权，TSP pipeline._apply_adj_factor 同语义
 * adjusted = raw × ∏(≤date 累积因子)/全累积因子 = raw / ∏(date 之后事件因子)）
 * 与 volume/amount/raw_close/raw_high/raw_low（精确直通）。
 *
 * <p>种子覆盖：2 只窗口内除权（600519.SH 两次、920982.BJ 两次）+
 * 多只单次除权 + 无因子标的（原样直通）——见 fixtures/manifest.json。
 * turnover_rate、consecutive_limit_ups/downs、quote_ts 属 M2 后续票的计算面，本测试不比对。
 */
class ForwardAdjustmentGoldenTest {

    static GoldenTable expected;
    static List<KlineRow> rawRows;
    static List<AdjustmentFactor> factors;

    @BeforeAll
    static void load() {
        expected = Fixtures.enrichedExpected();
        rawRows = Fixtures.seedKline();
        factors = Fixtures.adjFactors();
    }

    @Test
    void forwardAdjustedOhlcMatchesTspEnrichedOnSeedWindow() {
        assertThat(rawRows.size()).isEqualTo(expected.rowCount());

        List<KlineRow> adjusted = ForwardAdjustmentCalculator.forwardAdjust(rawRows, factors);
        assertThat(adjusted).hasSameSizeAs(rawRows);

        GoldenTable.Builder actual = GoldenTable.builder(
                "symbol", "date", "open", "high", "low", "close",
                "volume", "amount", "raw_close", "raw_high", "raw_low");
        for (int i = 0; i < rawRows.size(); i++) {
            KlineRow raw = rawRows.get(i);
            KlineRow adj = adjusted.get(i);
            actual.row(Fixtures.key(raw.symbol(), raw.date()),
                    raw.symbol(), raw.date(),
                    adj.open(), adj.high(), adj.low(), adj.close(),
                    raw.volume(), raw.amount(),
                    raw.close(), raw.high(), raw.low());
        }

        GoldenCompare.assertMatches(
                expected.select("symbol", "date", "open", "high", "low", "close",
                        "volume", "amount", "raw_close", "raw_high", "raw_low"),
                actual.build());
    }

    @Test
    void seedCoversAdjustmentEventsInsideWindow() {
        // 对拍有效性锚点：窗口内确有除权事件（否则前复权路径未被真实行使）
        LocalDate windowFirst = rawRows.get(0).date();
        LocalDate windowLast = rawRows.get(rawRows.size() - 1).date();
        long inWindow = factors.stream()
                .filter(f -> !f.tradeDate().isBefore(windowFirst) && !f.tradeDate().isAfter(windowLast))
                .count();
        assertThat(inWindow).isGreaterThanOrEqualTo(10);
        List<String> symbolsWithFactors = new ArrayList<>(factors.stream()
                .map(AdjustmentFactor::symbol).distinct().toList());
        assertThat(symbolsWithFactors).contains("600519.SH", "920982.BJ", "601899.SH");
    }
}
