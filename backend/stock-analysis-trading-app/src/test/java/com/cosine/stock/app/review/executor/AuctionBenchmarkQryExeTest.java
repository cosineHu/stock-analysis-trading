package com.cosine.stock.app.review.executor;

import com.cosine.stock.app.fuyao.FuyaoKeyResolver;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 盘前风向标单测：三条本地日K收益的数值口径（day0_oc/day0_pct/d1_pct）、
 * 无 key → source_unavailable、无数据 → no_data，以及 <b>缺数位必须回 null
 * 而非 NaN</b>（裸 NaN 违反 RFC 8259，前端 JSON.parse 直接崩——本类曾经把
 * double[] 缺失哨兵 NaN 原样装箱，这里锚死回归）。
 */
class AuctionBenchmarkQryExeTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LocalDate D0 = LocalDate.of(2026, 5, 6);
    private static final LocalDate D_PREV = LocalDate.of(2026, 5, 5);
    private static final LocalDate D_NEXT = LocalDate.of(2026, 5, 7);

    /** 响应体：{date, item:[…]}（fuyao short-term-benchmark 同形状）。 */
    private static final String PAYLOAD = """
            {"date":"2026-05-06","item":[
              {"thscode":"000001.SZ","ticker":"000001","name":"平安银行",
               "auction_pct":1.23,"tags":["社保重仓"]},
              {"thscode":"688981.SH","ticker":"688981","name":"中芯国际",
               "auction_pct":-0.5,"tags":[]}
            ]}
            """;

    private static FuyaoClient fuyaoReturning(String payload) {
        return new FuyaoClient(null, null) {
            @Override
            public Optional<JsonNode> shortTermBenchmark(String apiKey,
                                                                                        LocalDate target) {
                try {
                    return payload == null ? Optional.empty()
                            : Optional.of(JSON.readTree(payload));
                } catch (Exception e) {
                    return Optional.empty();
                }
            }
        };
    }

    /**
     * 本地日K桩：000001.SZ 三根（前收 10.0 → day0 开 10 收 11 → 次日收 12）；
     * 688981.SZ 无任何行（缺数 → 三值 null）。
     */
    private static ParquetKlineRepository klineWithThreeBars() {
        return new ParquetKlineRepository("unused") {
            @Override
            public List<LocalDate> partitionDatesDesc() {
                return List.of(D_NEXT, D0, D_PREV);
            }

            @Override
            public List<KlineRow> readDaily(String thscode, LocalDate start, LocalDate end) {
                if (!"000001.SZ".equals(thscode)) {
                    return List.of();
                }
                return List.of(
                        new KlineRow("000001.SZ", D_PREV, 10.0, 10.1, 9.9, 10.0, 1.0, 1.0),
                        new KlineRow("000001.SZ", D0, 10.0, 11.2, 9.8, 11.0, 1.0, 1.0),
                        new KlineRow("000001.SZ", D_NEXT, 11.0, 12.3, 10.9, 12.0, 1.0, 1.0));
            }
        };
    }

    private AuctionBenchmarkQryExe exe(FuyaoClient fuyao, String key) {
        return new AuctionBenchmarkQryExe(fuyao,
                key == null ? FuyaoKeyResolver.fixed(null, null)
                        : FuyaoKeyResolver.fixed(key, FuyaoKeyResolver.SOURCE_USER),
                klineWithThreeBars());
    }

    @Test
    void enrichesGainsFromLocalKline() {
        Map<String, Object> body = exe(fuyaoReturning(PAYLOAD), "k").query(D0);
        assertThat(body.get("state")).isEqualTo("ok");
        assertThat(body.get("trade_date")).isEqualTo("2026-05-06");
        assertThat(body.get("count")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        // 有日K的标的：开 10 → 收 11（oc=+10%），前收 10 → 收 11（pct=+10%），次日 11 → 12（d1≈+9.09%）
        Map<String, Object> first = items.get(0);
        assertThat((Double) first.get("day0_oc")).isCloseTo(0.10, within(1e-9));
        assertThat((Double) first.get("day0_pct")).isCloseTo(0.10, within(1e-9));
        assertThat((Double) first.get("d1_pct")).isCloseTo(12.0 / 11.0 - 1, within(1e-9));
        assertThat(first.get("auction_pct")).isEqualTo(1.23);
        assertThat((List<?>) first.get("tags")).isEqualTo(List.of("社保重仓"));
    }

    /** 缺数标的（无本地日K）→ 三值 null；整响应不得出现裸 NaN。 */
    @Test
    void missingKlineGivesNullsNeverNaN() {
        Map<String, Object> body = exe(fuyaoReturning(PAYLOAD), "k").query(D0);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        Map<String, Object> noData = items.get(1);
        assertThat(noData.get("day0_oc")).isNull();
        assertThat(noData.get("day0_pct")).isNull();
        assertThat(noData.get("d1_pct")).isNull();
        assertThat(String.valueOf(body)).as("缺数必须 null 不许 NaN").doesNotContain("NaN");
    }

    @Test
    void noKeyIsSourceUnavailableNotError() {
        Map<String, Object> body = exe(fuyaoReturning(PAYLOAD), null).query(D0);
        assertThat(body.get("state")).isEqualTo("source_unavailable");
        assertThat(body).doesNotContainKey("items");
    }

    /** 回退窗口内上游恒空 → no_data（不造数、不抛错）。 */
    @Test
    void emptyUpstreamAcrossFallbackIsNoData() {
        Map<String, Object> body = exe(fuyaoReturning(null), "k").query(D0);
        assertThat(body.get("state")).isEqualTo("no_data");
    }
}
