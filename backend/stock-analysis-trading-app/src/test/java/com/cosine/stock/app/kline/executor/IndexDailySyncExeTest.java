package com.cosine.stock.app.kline.executor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 指数数据面同步（checkpoint §三十三）：instruments 三所规范化入库 /
 * 空表回退核心四只固定清单 / 能力闸跳过 / 日K upsert 幂等。
 * TickFlowClient 以匿名子类桩替代（无网络——测试不触外网纪律）。
 */
class IndexDailySyncExeTest {

    @TempDir
    java.nio.file.Path dir;

    /** 桩客户端：instruments/daily 返回脚本化形状；hasCapability 可控。 */
    private static final class StubClient extends TickFlowClient {
        final Map<String, List<Map<String, Object>>> instrumentsByExchange;
        final Map<String, Object> dailyData;
        final boolean capable;

        StubClient(Map<String, List<Map<String, Object>>> instrumentsByExchange,
                   Map<String, Object> dailyData, boolean capable) {
            super(null, null, "none", null);
            this.instrumentsByExchange = instrumentsByExchange;
            this.dailyData = dailyData;
            this.capable = capable;
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode instrumentsByExchange(
                String apiKey, String exchange, String type) {
            return new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(
                    instrumentsByExchange.getOrDefault(exchange, List.of()));
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode dailyBatch(String apiKey,
                                                                  List<String> symbols,
                                                                  int count,
                                                                  Long startMs, Long endMs) {
            return new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(dailyData);
        }

        @Override
        public boolean hasCapability(String capability) {
            return capable;
        }
    }

    private SystemDataSourceKeys emptyKeys() {
        return provider -> Optional.empty();
    }

    private record Rig(IndexDailySyncExe exe, ParquetKlineRepository indexKline,
                       ParquetInstrumentsRepository indexInstruments) {
    }

    private Rig rig(TickFlowClient client) {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetKlineRepository indexKline =
                new ParquetKlineRepository(props.getDir(), "kline_index_daily");
        ParquetInstrumentsRepository indexInstruments =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_index");
        return new Rig(new IndexDailySyncExe(client, indexKline, indexInstruments,
                emptyKeys(), IndexQuoteNamesFixture.CORE), indexKline, indexInstruments);
    }

    /** 核心清单固定量（回退路径用——真实 CORE_INDEX_NAMES 语义镜像）。 */
    static final class IndexQuoteNamesFixture {
        static final Map<String, String> CORE = Map.of(
                "000001.SH", "上证指数", "399001.SZ", "深证成指",
                "399006.SZ", "创业板指", "899050.BJ", "北证50");
    }

    @Test
    void syncInstrumentsNormalizesThreeExchangesAndPersists() {
        Map<String, Object> sh = Map.of("symbol", "000001.SH", "name", "上证指数",
                "code", "000001", "exchange", "SH");
        Map<String, Object> sz = Map.of("symbol", "399001.SZ", "name", "深证成指");
        Rig rig = rig(new StubClient(
                Map.of("SH", List.of(sh), "SZ", List.of(sz), "BJ", List.of()),
                Map.of(), true));
        int count = rig.exe().syncInstruments();
        assertThat(count).isEqualTo(2);
        assertThat(rig.indexInstruments().all()).containsKeys("000001.SH", "399001.SZ");
        var row = rig.indexInstruments().all().get("399001.SZ");
        assertThat(row.name()).isEqualTo("深证成指");
        assertThat(row.type()).isEqualTo("index");
        assertThat(row.exchange()).isEqualTo("SZ");   // 缺 exchange 回请求交易所
        // 无 symbol 行丢弃（上游 normalize 同口径）
    }

    @Test
    void syncDailyFallsBackToCoreListWhenInstrumentsEmpty() {
        // instruments 全空（两次同步皆空）→ 回退核心四只；daily 桩返回其中一只的行情
        Map<String, Object> daily = Map.of("000001.SH", Map.of(
                "timestamp", List.of(1767225600000L),
                "open", List.of(10.0), "high", List.of(10.5),
                "low", List.of(9.9), "close", List.of(10.2),
                "volume", List.of(1000), "amount", List.of(10200.0)));
        Rig rig = rig(new StubClient(Map.of(), daily, true));
        int rows = rig.exe().syncDaily(30);
        assertThat(rows).isEqualTo(1);
        assertThat(rig.indexKline().partitionDatesDesc()).isNotEmpty();
    }

    @Test
    void capabilityGateSkipsWithoutClientCalls() {
        Rig rig = rig(new StubClient(Map.of(), Map.of(), false));
        int rows = rig.exe().syncDaily(30);
        assertThat(rows).isZero();
        assertThat(rig.indexKline().partitionDatesDesc()).isEmpty();
    }

    @Test
    void dailyUpsertIsIdempotentOnRerun() {
        Map<String, Object> daily = Map.of("000001.SH", Map.of(
                "timestamp", List.of(1767225600000L, 1767312000000L),
                "open", List.of(10.0, 10.2), "high", List.of(10.5, 10.7),
                "low", List.of(9.9, 10.1), "close", List.of(10.2, 10.4),
                "volume", List.of(1000, 1100), "amount", List.of(10200.0, 10400.0)));
        Rig rig = rig(new StubClient(Map.of(), daily, true));
        rig.indexInstruments().upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "000001.SH", "上证指数", "000001", "SH", "index")));
        rig.exe().syncInstruments();
        rig.exe().syncDaily(30);
        rig.exe().syncDaily(30);
        // 幂等锚：重复 upsert 行数守恒（两行不翻倍——(symbol,date) 去重）
        assertThat(rig.indexKline().readDaily("000001.SH", LocalDate.of(2025, 12, 1),
                LocalDate.of(2026, 12, 31))).hasSize(2);
    }
}
