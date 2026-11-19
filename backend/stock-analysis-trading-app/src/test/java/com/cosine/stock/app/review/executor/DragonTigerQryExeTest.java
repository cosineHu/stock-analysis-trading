package com.cosine.stock.app.review.executor;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 龙虎榜三榜单测：默认目标日=最近本地分区、非交易日 caller-error 沿本地交易日
 * 回退（state=fallback_prev）、ticker→thscode 维表归一、无 key/上游失败三态。
 * HTTP 恒 200——前端用 state 字段表达一切，这些测试锚死「不把上游异常上抛」。
 */
class DragonTigerQryExeTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LocalDate LATEST = LocalDate.of(2026, 5, 6);
    private static final LocalDate PREV = LocalDate.of(2026, 5, 5);
    private static final LocalDate PREV2 = LocalDate.of(2026, 5, 4);

    /** "all" 榜：thscode 缺失、只给 ticker（走维表归一路径）。 */
    private static final String ALL_BOARD = """
            {"trade_date":"2026-05-06","count":1,"stock_count":1,
             "stock_items":[{"thscode":null,"ticker":"000001","name":"平安银行",
               "change":10.02,"net_value":15000.5,"net_rate":12.3,
               "buy_value":22000.0,"sell_value":7000.0,"hot_rank":1}]}
            """;
    private static final String ORG_BOARD = """
            {"trade_date":"2026-05-06","count":0,"stock_count":0,"stock_items":[]}
            """;
    private static final String HOT_BOARD = """
            {"trade_date":"2026-05-06","hot_money_items":[
              {"name":"量化打板","buying":9800.0,"rows":[
                {"thscode":"000001.SZ","ticker":"000001","name":"平安银行",
                 "change":10.02,"net_value":15000.5,"net_rate":12.3,
                 "buy_value":22000.0,"sell_value":7000.0,"hot_rank":1}]}]}
            """;

    /** 分区序列桩：降序 [LATEST, PREV, PREV2]（M19 窗口口径需三分区）。 */
    private static ParquetKlineRepository klineStubs() {
        return new ParquetKlineRepository("unused") {
            @Override
            public List<LocalDate> partitionDatesDesc() {
                return List.of(LATEST, PREV, PREV2);
            }
        };
    }

    /** 维表桩：ticker 000001 → 000001.SZ。 */
    private static ParquetInstrumentsRepository instrumentsWithCode() {
        return new ParquetInstrumentsRepository("unused") {
            @Override
            public Map<String, InstrumentRow> all() {
                return Map.of("000001.SZ",
                        new InstrumentRow("000001.SZ", "平安银行", "000001", "SZSE", "stock"));
            }
        };
    }

    /** 桩：boardType→载荷表；遇 target=非交易日（2026-05-09 周六）抛 caller error。 */
    private static FuyaoClient fuyaoBoards(Map<String, String> byBoard, boolean throwCallerErrorOnSaturday) {
        return new FuyaoClient(null, null) {
            @Override
            public Optional<JsonNode> dragonTigerList(
                    String apiKey, String boardType, LocalDate target) {
                if (throwCallerErrorOnSaturday && target.getDayOfWeek().getValue() == 6) {
                    throw FuyaoException.callerError(1002, "非交易日", "req-1");
                }
                String payload = byBoard.get(boardType);
                try {
                    return payload == null ? Optional.empty() : Optional.of(JSON.readTree(payload));
                } catch (Exception e) {
                    return Optional.empty();
                }
            }
        };
    }

    /** enriched 分区桩：按日返回预置行；未登记日期空表（fail-open 同形）。 */
    private static ParquetEnrichedRepository enrichedWith(Map<LocalDate, List<EnrichedRow>> byDate) {
        return new ParquetEnrichedRepository("unused") {
            @Override
            public List<EnrichedRow> readPartitionAll(LocalDate date) {
                return byDate.getOrDefault(date, List.of());
            }
        };
    }

    /** enriched 行最小构造（仅 symbol/date/连板数被本测试消费）。 */
    private static EnrichedRow enrichedRow(String symbol, LocalDate date, long ups) {
        return new EnrichedRow(symbol, date, 10, 11, 9.8, 11, 1000.0, 11000.0,
                11, 11, 11, null, ups, 0, null);
    }

    private DragonTigerQryExe exe(FuyaoClient fuyao, String key) {
        return exe(fuyao, key, enrichedWith(Map.of()));
    }

    private DragonTigerQryExe exe(FuyaoClient fuyao, String key,
                                  ParquetEnrichedRepository enriched) {
        return new DragonTigerQryExe(fuyao,
                key == null ? FuyaoKeyResolver.fixed(null, null)
                        : FuyaoKeyResolver.fixed(key, FuyaoKeyResolver.SOURCE_USER),
                klineStubs(), instrumentsWithCode(), enriched);
    }

    @Test
    void aggregatesThreeBoardsWithTickerNormalization() {
        Map<String, Object> body = exe(fuyaoBoards(Map.of(
                "all", ALL_BOARD, "org", ORG_BOARD, "hot_money", HOT_BOARD), false), "k")
                .query(LATEST);
        assertThat(body.get("state")).isEqualTo("ok");
        assertThat(body.get("trade_date")).isEqualTo("2026-05-06");
        // all 榜：ticker 经维表归一成 thscode
        Map<?, ?> allSection = body.get("all") instanceof Map<?, ?> m ? m : Map.of();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> allItems = (List<Map<String, Object>>) allSection.get("stock_items");
        assertThat(allItems).hasSize(1);
        assertThat(allItems.get(0).get("thscode")).isEqualTo("000001.SZ");
        assertThat(allItems.get(0).get("net_value")).isEqualTo(15000.5);
        // org 榜空表 → stock_items 空（成功空形，不是 null 整段）
        assertThat(body.get("org")).isNotNull();
        // hot_money 榜走 hot_money_items 形状
        @SuppressWarnings("unchecked")
        Map<String, Object> hot = (Map<String, Object>) body.get("hot_money");
        assertThat(hot).isNotNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotItems = (List<Map<String, Object>>) hot.get("hot_money_items");
        assertThat(hotItems.get(0).get("name")).isEqualTo("量化打板");
        assertThat(hotItems.get(0).get("buying")).isEqualTo(9800.0);
    }

    /** 显式非交易日（周六）→ fuyao 1002 caller error → 沿本地分区回退到上一交易日。 */
    @Test
    void saturdayRequestFallsBackToPreviousTradingDay() {
        // 周六 2026-05-09：上游对非交易日回 1002 → 回退 LATEST(05-06 周三)，state 标注回退
        Map<String, Object> body = exe(fuyaoBoards(Map.of(
                "all", ALL_BOARD, "org", ORG_BOARD, "hot_money", HOT_BOARD), true), "k")
                .query(LocalDate.of(2026, 5, 9));
        assertThat(body.get("state")).as("回退一步 → fallback_prev").isEqualTo("fallback_prev");
        assertThat(body.get("trade_date")).isEqualTo("2026-05-06");
    }

    @Test
    void noKeyIsSourceUnavailable() {
        Map<String, Object> body = exe(fuyaoBoards(Map.of(), false), null).query(LATEST);
        assertThat(body.get("state")).isEqualTo("source_unavailable");
    }

    /** 上游持续空 → no_data（不抛错；HTTP 恒 200 由 controller 面）。 */
    @Test
    void emptyUpstreamIsNoData() {
        Map<String, Object> body = exe(fuyaoBoards(Map.of(), false), "k").query(LATEST);
        assertThat(body.get("state")).isEqualTo("no_data");
    }

    // ---- M17-P1：concept_list 透传 + prev_boards/ladder_note 连板状态 ----

    /** 口径表（ladderNote 静态纯函数）：对齐开盘啦行内形态，含 [M19] 窗口口径。 */
    @Test
    void ladderNoteCoversAllShapes() {
        assertThat(DragonTigerQryExe.ladderNote(null, 1, 1)).isEqualTo("首板");
        assertThat(DragonTigerQryExe.ladderNote(null, 3, 3)).isEqualTo("3连板");
        // 注：(prev=2, today=1) 是现实中不可能的组合（昨日2板今日再板必为3连板）——
        // 连续口径自洽，today 信息优先分支不为此虚构组合开口
        assertThat(DragonTigerQryExe.ladderNote(1, 0, 1)).isEqualTo("昨日首板");
        assertThat(DragonTigerQryExe.ladderNote(4, 0, 1)).isEqualTo("昨4连板");
        assertThat(DragonTigerQryExe.ladderNote(2, null, 2)).isEqualTo("昨2连板");
        assertThat(DragonTigerQryExe.ladderNote(null, null, 0)).isNull();
        assertThat(DragonTigerQryExe.ladderNote(0, 0, 0)).isNull();
        // [M19] 窗口口径：今日首板 + 近 3 日 2 次涨停 → 3天2板（连续口径优先不触发）
        assertThat(DragonTigerQryExe.ladderNote(null, 1, 2)).isEqualTo("3天2板");
        assertThat(DragonTigerQryExe.ladderNote(1, 1, 2)).isEqualTo("3天2板");
        // 窗口不完整（T-2 分区缺 k=null）→ 首板如实降级
        assertThat(DragonTigerQryExe.ladderNote(null, 1, null)).isEqualTo("首板");
        // 连续口径优先：2 连板即使窗口 k=2/3 也标连板
        assertThat(DragonTigerQryExe.ladderNote(1, 2, 2)).isEqualTo("2连板");
    }

    /** 三分区 enriched → 行级 prev_boards/ladder_note（含 [M19] 窗口口径）；无数据行如实 null。 */
    @Test
    void ladderFieldsDerivedFromEnrichedPartitions() {
        String board = """
                {"trade_date":"2026-05-06","count":4,"stock_count":4,"stock_items":[
                 {"thscode":"000001.SZ","ticker":"000001","name":"平安银行","change":-1.0,
                  "net_value":1.0,"net_rate":0.1,"buy_value":2.0,"sell_value":1.0,"hot_rank":1},
                 {"thscode":"600519.SH","ticker":"600519","name":"贵州茅台","change":10.01,
                  "net_value":1.0,"net_rate":0.1,"buy_value":2.0,"sell_value":1.0,"hot_rank":2,
                  "concept_list":[{"name":"白酒"},{"name":"消费"}]},
                 {"thscode":"000002.SZ","ticker":"000002","name":"万科A","change":-2.0,
                  "net_value":1.0,"net_rate":0.1,"buy_value":2.0,"sell_value":1.0,"hot_rank":3},
                 {"thscode":"000003.SZ","ticker":"000003","name":"深发展B","change":10.0,
                  "net_value":1.0,"net_rate":0.1,"buy_value":2.0,"sell_value":1.0,"hot_rank":4}]}
                """;
        Map<LocalDate, List<EnrichedRow>> partitions = Map.of(
                PREV2, List.of(
                        enrichedRow("000003.SZ", PREV2, 1)),    // T-2 涨停（窗口原料）
                PREV, List.of(
                        enrichedRow("000001.SZ", PREV, 4),
                        enrichedRow("000002.SZ", PREV, 1)),
                LATEST, List.of(
                        enrichedRow("600519.SH", LATEST, 3),
                        enrichedRow("000001.SZ", LATEST, 0),
                        enrichedRow("000003.SZ", LATEST, 1)));  // 今日首板（连续口径=1）
        Map<String, Object> body = exe(fuyaoBoards(Map.of(
                "all", board, "org", ORG_BOARD, "hot_money", HOT_BOARD), false), "k",
                enrichedWith(partitions)).query(LATEST);
        assertThat(body.get("state")).isEqualTo("ok");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>)
                ((Map<?, ?>) body.get("all")).get("stock_items");
        assertThat(items).hasSize(4);
        // 平安银行：昨4连板、今日未板 → 「昨4连板」断板暗示
        assertThat(items.get(0).get("prev_boards")).isEqualTo(4);
        assertThat(items.get(0).get("ladder_note")).isEqualTo("昨4连板");
        // 贵州茅台：今日3连板（连续口径优先，concept_list 同行透传）
        assertThat(items.get(1).get("prev_boards")).isNull();
        assertThat(items.get(1).get("ladder_note")).isEqualTo("3连板");
        @SuppressWarnings("unchecked")
        List<String> concepts = (List<String>) items.get(1).get("concept_list");
        assertThat(concepts).containsExactly("白酒", "消费");
        // 万科A：昨日首板、今日未板 → 「昨日首板」
        assertThat(items.get(2).get("prev_boards")).isEqualTo(1);
        assertThat(items.get(2).get("ladder_note")).isEqualTo("昨日首板");
        // 深发展B：T-2 涨停 + 今日首板（昨日未板）→ [M19] 窗口口径「3天2板」
        assertThat(items.get(3).get("prev_boards")).isNull();
        assertThat(items.get(3).get("ladder_note")).isEqualTo("3天2板");
    }

    /** 两分区皆缺（无 enriched 面）→ 行级三字段 null，主榜数据不受影响（fail-open）。 */
    @Test
    void missingEnrichedPartitionsDegradetoNullLadderFields() {
        Map<String, Object> body = exe(fuyaoBoards(Map.of(
                "all", ALL_BOARD, "org", ORG_BOARD, "hot_money", HOT_BOARD), false), "k")
                .query(LATEST);
        assertThat(body.get("state")).isEqualTo("ok");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>)
                ((Map<?, ?>) body.get("all")).get("stock_items");
        assertThat(items.get(0).get("prev_boards")).isNull();
        assertThat(items.get(0).get("ladder_note")).isNull();
        assertThat(items.get(0).get("concept_list")).isNull();
        // 主数据完好
        assertThat(items.get(0).get("net_value")).isEqualTo(15000.5);
    }
}
