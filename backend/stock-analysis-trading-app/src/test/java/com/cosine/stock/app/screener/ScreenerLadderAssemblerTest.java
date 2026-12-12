package com.cosine.stock.app.screener;

import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.indicator.LimitStreak;
import com.cosine.stock.domain.market.AuctionQuote;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.LimitBreakPoolEntry;
import com.cosine.stock.domain.market.LimitUpPoolEntry;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 票 M3-02 纯组装单元：官方池/炸板/断板/竞价 pending 行语义、tiers 分组排序、
 * sealed 统计口径、is_one_word OHLC 判定与 null 保留（不冒充官方、不补零）。
 */
class ScreenerLadderAssemblerTest {

    static final LocalDate DAY = LocalDate.of(2026, 9, 7);

    static StrategyBar bar(String symbol, double open, double high, double low, double close,
                           int upStreak) {
        KlineRow raw = new KlineRow(symbol, DAY, open, high, low, close, 1_000_000.0, 5e7);
        return new StrategyBar(EnrichedRow.builder(raw, raw)
                .streaks(new LimitStreak(upStreak, 0)).build(), null, null, null);
    }

    // ---------------- 涨停池行 ----------------

    @Test
    void limitUpRowsOfficialFieldsWithRealSeal() {
        List<LimitUpPoolEntry> ups = List.of(new LimitUpPoolEntry(
                "600001.SH", "连板序列股", false, false, 13.31, 10.0,
                "09:32:00", "业绩增长", "3 连板", 3, 5.2e7, 6.1e7));
        List<Map<String, Object>> rows = ScreenerLadderAssembler.limitUpRows(ups, Map.of(), Map.of());

        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("symbol")).isEqualTo("600001.SH");
        assertThat(row.get("name")).isEqualTo("连板序列股");       // 官方 name
        assertThat(row.get("close")).isEqualTo(13.31);            // 官方 last_price
        assertThat(row.get("status")).isEqualTo("limit_up");
        assertThat(row.get("sealed_status")).isEqualTo("real");
        assertThat(row.get("sealed_vol")).isEqualTo(5.2e7);       // 封单额
        assertThat(row.get("consecutive_limit_ups")).isEqualTo(3L);   // 官方连板数（long 直通）
        assertThat(row.get("_boards")).isEqualTo(3);              // 官方 continue_day_cnt
    }

    @Test
    void limitUpRowsBoardsFallbackLadderThenOne() {
        List<LimitUpPoolEntry> ups = List.of(
                new LimitUpPoolEntry("600001.SH", "a", null, null, null, null,
                        null, null, null, null, null, null),      // continue_day_cnt 缺失
                new LimitUpPoolEntry("000001.SZ", "b", null, null, null, null,
                        null, null, null, null, null, null));
        Map<String, Integer> ladder = Map.of("000001.SZ", 1);     // 天梯兜底仅命中一支
        Map<String, Object> first = ScreenerLadderAssembler
                .limitUpRows(ups.subList(0, 1), Map.of(), Map.of()).get(0);
        Map<String, Object> second = ScreenerLadderAssembler
                .limitUpRows(ups.subList(1, 2), ladder, Map.of()).get(0);
        assertThat(first.get("_boards")).isEqualTo(1);            // 池成员至少首板
        assertThat(second.get("_boards")).isEqualTo(1);           // 天梯 board_num 兜底
    }

    // ---------------- 炸板/断板行 ----------------

    @Test
    void limitBreakRowsFakeSealWithPrevPlusOneBoards() {
        List<LimitBreakPoolEntry> breaks = List.of(new LimitBreakPoolEntry(
                "600003.SH", "炸板股", 43.12, 7.05, 2, 12.3, null));
        List<Map<String, Object>> rows = ScreenerLadderAssembler.limitBreakRows(
                breaks, Map.of("600003.SH", 2L), Map.of());
        assertThat(rows.get(0).get("status")).isEqualTo("broken");
        assertThat(rows.get(0).get("sealed_status")).isEqualTo("fake");
        assertThat(rows.get(0).get("sealed_vol")).isNull();       // 炸板无封单，不补零
        assertThat(rows.get(0).get("_boards")).isEqualTo(3);      // 前日 2 板 + 1
        assertThat(rows.get(0).get("open_times")).isNull();       // 契约行不带池专有字段
    }

    @Test
    void failedRowsDetectPrevStreakNotInPools() {
        List<LimitUpPoolEntry> ups = List.of(new LimitUpPoolEntry(
                "600001.SH", "a", null, null, null, null, null, null, null, 3, null, null));
        List<LimitBreakPoolEntry> breaks = List.of(new LimitBreakPoolEntry(
                "600003.SH", "b", null, null, null, null, null));
        List<Map<String, Object>> rows = ScreenerLadderAssembler.failedRows(
                ups, breaks, Map.of("600001.SH", 2L, "600003.SH", 1L, "600005.SH", 4L), Map.of());
        // 仅 600005（前日 4 板、今日既不在涨停池也不在炸板池）→ failed
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("symbol")).isEqualTo("600005.SH");
        assertThat(rows.get(0).get("status")).isEqualTo("failed");
        assertThat(rows.get(0).get("sealed_status")).isNull();
        assertThat(rows.get(0).get("_boards")).isEqualTo(5);
    }

    // ---------------- 竞价 pending 行 ----------------

    @Test
    void auctionPendingRowsOnlyAtLimitWithPrevStreak() {
        List<AuctionQuote> quotes = List.of(
                new AuctionQuote("600001.SH", "a", 14.64, 10.0, null, null, null, 13.31,
                        null, null, null),                            // 触板（14.64-13.31×1.1）
                new AuctionQuote("600003.SH", "b", 14.0, 5.19, null, null, null, 13.31,
                        null, null, null),                            // 未触板
                new AuctionQuote("600006.SH", "c", 14.64, 10.0, null, null, null, 13.31,
                        null, null, null));                           // 触板但前日无连板
        List<Map<String, Object>> rows = ScreenerLadderAssembler.auctionPendingRows(
                quotes, Map.of("600001.SH", 3L), DAY, Map.of());
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("symbol")).isEqualTo("600001.SH");
        assertThat(rows.get(0).get("status")).isEqualTo("limit_up");
        assertThat(rows.get(0).get("sealed_status")).isEqualTo("pending");   // 未落定，不冒充 real
        assertThat(rows.get(0).get("sealed_vol")).isNull();           // 竞价无封单口径
        assertThat(rows.get(0).get("_boards")).isEqualTo(4);
    }

    @Test
    void declaredInstrumentLimitTakesPrecedenceOverComputed() {
        // M148 翻面（上游 49d8df40b）：as_of==当日的维表声明价是第一优先源——
        // 除权日参考价现算会失真，声明价即交易所权威值；preClose 现算涨停 14.64
        // 触不到，声明 12.45 触及（12.46 ≥ 12.445 容差内）→ 行按声明价口径出
        //（同夹具无声明价时无行——现算口径判不到，即判定的驱动力是声明价）
        Map<String, ParquetInstrumentsRepository.InstrumentRow> instruments = Map.of(
                "600001.SH", new ParquetInstrumentsRepository.InstrumentRow(
                        "600001.SH", "a", "600001", "SH", "stock", null,
                        null, null, null, null, 12.45, 11.0, DAY.toString()));
        List<AuctionQuote> quotes = List.of(new AuctionQuote("600001.SH", "a", 12.46, 9.0,
                null, null, null, 13.31, null, null, null));
        List<Map<String, Object>> rows = ScreenerLadderAssembler.auctionPendingRows(
                quotes, Map.of("600001.SH", 3L), DAY, instruments);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("status")).isEqualTo("limit_up");
    }

    @Test
    void effectiveLimitUpFailsClosedWithoutBothSources() {
        // ① 声明价 as_of 过期 + preClose 缺失 → null 不判定（不落合成回退）
        ParquetInstrumentsRepository.InstrumentRow stale =
                new ParquetInstrumentsRepository.InstrumentRow(
                        "600001.SH", "a", "600001", "SH", "stock", null,
                        null, null, null, null, 12.5, null, DAY.minusDays(1).toString());
        assertThat(ScreenerLadderAssembler.effectiveLimitUp("600001.SH", DAY, "a",
                null, stale)).isNull();
        // ② as_of 匹配但 ≥10000 哨兵（新股无涨跌幅窗口占位）→ null 不判定
        assertThat(ScreenerLadderAssembler.effectiveLimitUp("600001.SH", DAY, "a",
                13.31, new ParquetInstrumentsRepository.InstrumentRow(
                        "600001.SH", "a", "600001", "SH", "stock", null,
                        null, null, null, null, 20000.0, null, DAY.toString()))).isNull();
        // ③ 无声明价 → 会话参考价现算兜底（整数分半进位）
        assertThat(ScreenerLadderAssembler.effectiveLimitUp("600001.SH", DAY, "a",
                13.31, null)).isCloseTo(14.64, within(1e-9));
    }

    // ---------------- tiers 分组与排序 ----------------

    @Test
    void tiersOrderedByBoardsDescThenStatusThenSymbol() {
        List<Map<String, Object>> rows = List.of(
                ScreenerLadderAssembler.stockRow("600001.SH", null, null, null, 3, 0,
                        "failed", null, null, null, 4),
                ScreenerLadderAssembler.stockRow("000002.SZ", null, null, null, 0, 0,
                        "broken", "fake", null, null, 4),
                ScreenerLadderAssembler.stockRow("000001.SZ", null, null, null, 4, 0,
                        "limit_up", "real", null, null, 4),
                ScreenerLadderAssembler.stockRow("600005.SH", null, null, null, 1, 0,
                        "limit_up", "real", null, null, 1));
        List<Map<String, Object>> tiers = ScreenerLadderAssembler.tiersOf(rows, "limit_up", "broken");
        assertThat(tiers).hasSize(2);
        assertThat(tiers.get(0).get("boards")).isEqualTo(4);
        assertThat(tiers.get(0).get("count")).isEqualTo(3);
        List<?> stocks = (List<?>) tiers.get(0).get("stocks");
        // 层内：主状态 → 炸 → 断；同级 symbol 升序
        assertThat(stocks.get(0).toString()).contains("000001.SZ");
        assertThat(stocks.get(1).toString()).contains("000002.SZ");
        assertThat(stocks.get(2).toString()).contains("600001.SH");
        assertThat(tiers.get(1).get("boards")).isEqualTo(1);
        // 行内 _boards 已被消费移除
        assertThat(stocks.get(0).toString()).doesNotContain("_boards");
    }

    // ---------------- sealed 统计 ----------------

    @Test
    void sealedCountsFromTiersAggregatesBySealedStatus() {
        List<Map<String, Object>> rows = List.of(
                ScreenerLadderAssembler.stockRow("a.SH", null, null, null, 1, 0,
                        "limit_up", "real", null, null, 1),
                ScreenerLadderAssembler.stockRow("b.SH", null, null, null, 1, 0,
                        "broken", "fake", null, null, 2),
                ScreenerLadderAssembler.stockRow("c.SH", null, null, null, 1, 0,
                        "limit_up", "pending", null, null, 2),
                ScreenerLadderAssembler.stockRow("d.SH", null, null, null, 1, 0,
                        "failed", null, null, null, 3));
        List<Map<String, Object>> tiers = ScreenerLadderAssembler.tiersOf(rows, "limit_up", "broken");
        assertThat(ScreenerLadderAssembler.sealedCountsFromTiers(tiers))
                .containsEntry("real", 1).containsEntry("fake", 1).containsEntry("pending", 1);
        assertThat(ScreenerLadderAssembler.sealedCounts(0, 0, 0))
                .containsEntry("real", 0).containsEntry("fake", 0).containsEntry("pending", 0);
    }

    // ---------------- is_one_word ----------------

    @Test
    void isOneWordDetectsFlatOhlcAndNullWhenBarMissing() {
        assertThat(ScreenerLadderAssembler.isOneWord(
                bar("600001.SH", 13.31, 13.31, 13.31, 13.31, 1))).isTrue();
        assertThat(ScreenerLadderAssembler.isOneWord(
                bar("600001.SH", 13.0, 13.31, 12.9, 13.31, 1))).isFalse();
        // 无本地 bar（盘中当日分区未落盘）→ null（无法判定，不以 false 冒充）
        assertThat(ScreenerLadderAssembler.isOneWord(null)).isNull();
    }

    // ---------------- 本地回退行 ----------------

    @Test
    void localRowsKeepTicketSevenShapePlusNullSealed() {
        Map<String, StrategyBar> bars = new TreeMap<>();
        bars.put("600001.SH", bar("600001.SH", 13.31, 13.31, 13.31, 13.31, 3));
        bars.put("000001.SZ", bar("000001.SZ", 22.0, 22.0, 22.0, 22.0, 1));
        bars.put("000002.SZ", bar("000002.SZ", 8.0, 8.08, 7.92, 8.0, 0));   // 无连板不出行
        List<Map<String, Object>> rows = ScreenerLadderAssembler.localRows(bars, false, "limit_up");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("symbol")).isEqualTo("000001.SZ");       // Map 序（symbol 升序）
        assertThat(rows.get(0).get("sealed_status")).isNull();              // 本地口径无封单源
        assertThat(rows.get(0).get("status")).isEqualTo("limit_up");
        assertThat(rows.get(0).get("is_one_word")).isEqualTo(true);         // 一字板 OHLC 判定
    }

    // ---------------- promotion（M17-P2 连板晋级率） ----------------

    @Test
    void promotionRatesComputedPerBoardLevel() {
        // 昨日：首板×4、2板×3、3板×1；今日：2板×2（4 首板晋级 2）、3板×1、4板×1
        Map<String, Long> prev = Map.of(
                "000001.SZ", 1L, "000002.SZ", 1L, "000003.SZ", 1L, "000004.SZ", 1L,
                "100001.SZ", 2L, "100002.SZ", 2L, "100003.SZ", 2L,
                "200001.SZ", 3L);
        Map<String, Long> today = Map.of(
                "000001.SZ", 2L, "000002.SZ", 2L,
                "100001.SZ", 3L,
                "200001.SZ", 4L);
        List<Map<String, Object>> rows = ScreenerLadderAssembler.promotionRows(prev, today);
        assertThat(rows).hasSize(3);    // maxFrom = 今日最大 4 板 - 1 = 3
        // from=1：昨日 4 → 今日 2，rate = 0.5
        assertThat(rows.get(0).get("from")).isEqualTo(1);
        assertThat(rows.get(0).get("yesterday")).isEqualTo(4);
        assertThat(rows.get(0).get("today")).isEqualTo(2);
        assertThat(rows.get(0).get("rate")).isEqualTo(0.5);
        // from=2：昨日 3 → 今日 1，rate ≈ 0.333
        assertThat(rows.get(1).get("yesterday")).isEqualTo(3);
        assertThat(rows.get(1).get("today")).isEqualTo(1);
        assertThat((Double) rows.get(1).get("rate")).isCloseTo(0.333,
                org.assertj.core.data.Offset.offset(0.001));
        // from=3：昨日 1 → 今日 1，rate = 1.0
        assertThat(rows.get(2).get("rate")).isEqualTo(1.0);
    }

    @Test
    void promotionHandlesZeroYesterdayAndEmptySides() {
        // 昨日无 2 板 → from=2 行 rate=null（分母 0 不冒充 0%）
        Map<String, Long> prev = Map.of("000001.SZ", 1L);
        Map<String, Long> today = Map.of("100001.SZ", 3L);
        List<Map<String, Object>> rows = ScreenerLadderAssembler.promotionRows(prev, today);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(1).get("from")).isEqualTo(2);
        assertThat(rows.get(1).get("yesterday")).isEqualTo(0);
        assertThat(rows.get(1).get("rate")).isNull();
        // 昨日侧空 → 无基准，空数组（非 null，前端零判断）
        assertThat(ScreenerLadderAssembler.promotionRows(Map.of(), today)).isEmpty();
        // [M25-P1] 今日侧空但昨日有 → 「全断」事实（today=0/rate=0.0），不再是空数组
        List<Map<String, Object>> allBroken = ScreenerLadderAssembler.promotionRows(prev, Map.of());
        assertThat(allBroken).hasSize(1);
        assertThat(allBroken.get(0).get("from")).isEqualTo(1);
        assertThat(allBroken.get(0).get("yesterday")).isEqualTo(1);
        assertThat(allBroken.get(0).get("today")).isEqualTo(0);
        assertThat(allBroken.get(0).get("rate")).isEqualTo(0.0);
    }

    /** [M25-P1] 高位板集体断板：昨日 5 板今日全断、今日最高仅首板 → 行不丢。 */
    @Test
    void promotionKeepsHighRungWhenAllBroken() {
        Map<String, Long> prev = Map.of("600001.SH", 5L, "600002.SH", 4L, "000001.SZ", 1L);
        // 今日仅一个首板（连板数 1 → 不进 todayConsec）
        List<Map<String, Object>> rows = ScreenerLadderAssembler.promotionRows(prev, Map.of());
        assertThat(rows).hasSize(5);   // maxFrom = 昨日最高 5
        Map<String, Object> top = rows.get(4);
        assertThat(top.get("from")).isEqualTo(5);
        assertThat(top.get("yesterday")).isEqualTo(1);
        assertThat(top.get("today")).isEqualTo(0);
        assertThat(top.get("rate")).isEqualTo(0.0);
        assertThat((List<?>) top.get("promoted")).isEmpty();
        assertThat((List<?>) top.get("broken")).hasSize(1);
    }

    /** [M25-P1] promoted/broken 成员名单：严格连续口径切分 + symbol 升序 + nameOf 解析。 */
    @Test
    void promotionSplitsPromotedAndBrokenMembers() {
        Map<String, Long> prev = Map.of(
                "600003.SH", 1L, "600001.SH", 1L, "000002.SZ", 1L,   // 首板三只
                "600009.SH", 2L);                                    // 2 板一只
        Map<String, Long> today = Map.of(
                "600003.SH", 2L,      // 晋级
                "600009.SH", 3L);     // 晋级
        List<Map<String, Object>> rows = ScreenerLadderAssembler.promotionRows(
                prev, today, s -> s.equals("600003.SH") ? "晋级股" : null);
        assertThat(rows).hasSize(2);   // 昨日最高 2 板 → from=1,2
        Map<String, Object> from1 = rows.get(0);
        assertThat(from1.get("yesterday")).isEqualTo(3);
        assertThat(from1.get("today")).isEqualTo(1);
        List<?> promoted = (List<?>) from1.get("promoted");
        assertThat(promoted).hasSize(1);
        assertThat(((Map<?, ?>) promoted.get(0)).get("symbol")).isEqualTo("600003.SH");
        assertThat(((Map<?, ?>) promoted.get(0)).get("name")).isEqualTo("晋级股");
        List<?> broken = (List<?>) from1.get("broken");
        assertThat(broken).hasSize(2);
        // 升序：000002.SZ 先于 600001.SH
        assertThat(((Map<?, ?>) broken.get(0)).get("symbol")).isEqualTo("000002.SZ");
        assertThat(((Map<?, ?>) broken.get(1)).get("symbol")).isEqualTo("600001.SH");
        assertThat(((Map<?, ?>) broken.get(0)).get("name")).isNull();   // nameOf 未命中 → null 不造名
        // from=2：昨 1 → 今 1，全晋级
        Map<String, Object> from2 = rows.get(1);
        assertThat(((List<?>) from2.get("promoted"))).hasSize(1);
        assertThat(((List<?>) from2.get("broken"))).isEmpty();
    }
}
