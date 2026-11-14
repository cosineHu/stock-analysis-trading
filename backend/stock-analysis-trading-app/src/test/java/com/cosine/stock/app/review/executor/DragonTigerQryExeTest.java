package com.cosine.stock.app.review.executor;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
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

    /** 分区序列桩：降序 [LATEST, PREV]。 */
    private static ParquetKlineRepository klineStubs() {
        return new ParquetKlineRepository("unused") {
            @Override
            public List<LocalDate> partitionDatesDesc() {
                return List.of(LATEST, PREV);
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

    private DragonTigerQryExe exe(FuyaoClient fuyao, String key) {
        return new DragonTigerQryExe(fuyao,
                key == null ? FuyaoKeyResolver.fixed(null, null)
                        : FuyaoKeyResolver.fixed(key, FuyaoKeyResolver.SOURCE_USER),
                klineStubs(), instrumentsWithCode());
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
}
