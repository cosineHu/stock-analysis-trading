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
    private static class StubClient extends TickFlowClient {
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
                emptyKeys()), indexKline, indexInstruments);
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

    /** [M30 修] 单所失败保留存量：SH 恒抛 → SZ fresh 覆盖、SH 存量行不蒸发。 */
    @Test
    void syncInstrumentsRetainsExistingRowsOnExchangeFailure() {
        Rig rig = rig(new StubClient(
                Map.of("SZ", List.of(Map.of("symbol", "399001.SZ", "name", "深证成指")),
                       "BJ", List.of()),
                Map.of(), true) {
            @Override
            public com.fasterxml.jackson.databind.JsonNode instrumentsByExchange(
                    String apiKey, String exchange, String type) {
                if ("SH".equals(exchange)) {
                    throw com.cosine.stock.infrastructure.provider.tickflow.TickFlowException
                            .upstream(500, "SH upstream boom");
                }
                return super.instrumentsByExchange(apiKey, exchange, type);
            }
        });
        // 存量目录含 SH 行（2026-09-07 前的正常形态）
        rig.indexInstruments().upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "000001.SH", "上证指数", "000001", "SH", "index")));
        int count = rig.exe().syncInstruments();
        // 入库 = SZ fresh 1 + SH 存量 1（修复前 = 1，SH 被全量覆写抹除）
        assertThat(count).isEqualTo(2);
        assertThat(rig.indexInstruments().all()).containsKey("000001.SH");
        var sh = rig.indexInstruments().all().get("000001.SH");
        assertThat(sh.name()).isEqualTo("上证指数");   // 存量行原样保留
        var sz = rig.indexInstruments().all().get("399001.SZ");
        assertThat(sz.name()).isEqualTo("深证成指");   // 成功所 fresh 为准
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

    /** 分块容错（M11-P0.5 实测驱动）：单块 reset 重试耗尽 → 跳过该块继续，其余块照常入库。 */
    @Test
    void chunkResetSkipsChunkAndContinuesRemaining() {
        // 101 只 → 2 块；首块（前 100 只）调用恒抛，尾块返回 000001.SH 行情
        List<Map<String, Object>> many = new java.util.ArrayList<>();
        for (int i = 0; i < 101; i++) {
            many.add(Map.of("symbol", String.format("%06d.BJ", 800000 + i), "name", "idx" + i,
                    "code", String.format("%06d", 800000 + i), "exchange", "BJ"));
        }
        Map<String, Object> tail = Map.of("800100.BJ", Map.of(
                "timestamp", List.of(1767225600000L),
                "open", List.of(10.0), "high", List.of(10.5),
                "low", List.of(9.9), "close", List.of(10.2),
                "volume", List.of(1000), "amount", List.of(10200.0)));
        IndexDailySyncExe.CHUNK_RETRY_BACKOFF_MS = new long[] {0, 0};
        try {
            Rig rig = rig(new ThrowingThenDataStubClient(tail));
            rig.indexInstruments().upsert(many.stream()
                    .map(m -> new ParquetInstrumentsRepository.InstrumentRow(
                            String.valueOf(m.get("symbol")), String.valueOf(m.get("name")),
                            String.valueOf(m.get("code")), "BJ", "index"))
                    .toList());
            int rows = rig.exe().syncDaily(30);
            assertThat(rows).as("尾块成功入库（首块跳过不拖垮整步）").isEqualTo(1);
        } finally {
            IndexDailySyncExe.CHUNK_RETRY_BACKOFF_MS = new long[] {5_000, 15_000};
        }
    }

    /** 全部块失败 → fail-closed 抛出（不假成功——宁可进 error_summary）。 */
    @Test
    void allChunksFailThrowsFailClosed() {
        List<Map<String, Object>> many = new java.util.ArrayList<>();
        for (int i = 0; i < 101; i++) {
            many.add(Map.of("symbol", String.format("%06d.BJ", 800000 + i), "name", "idx" + i,
                    "code", String.format("%06d", 800000 + i), "exchange", "BJ"));
        }
        IndexDailySyncExe.CHUNK_RETRY_BACKOFF_MS = new long[] {0, 0};
        try {
            Rig rig = rig(new AlwaysThrowingStubClient());
            rig.indexInstruments().upsert(many.stream()
                    .map(m -> new ParquetInstrumentsRepository.InstrumentRow(
                            String.valueOf(m.get("symbol")), String.valueOf(m.get("name")),
                            String.valueOf(m.get("code")), "BJ", "index"))
                    .toList());
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> rig.exe().syncDaily(30))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("all 2 chunks failed");
        } finally {
            IndexDailySyncExe.CHUNK_RETRY_BACKOFF_MS = new long[] {5_000, 15_000};
        }
    }

    /** 首块抛 / 尾块成功的桩（按调用次序切换脚本）。 */
    private static final class ThrowingThenDataStubClient extends StubClient {
        private int calls = 0;

        ThrowingThenDataStubClient(Map<String, List<Map<String, Object>>> instrumentsByExchange,
                                   Map<String, Object> dailyData, boolean capable) {
            super(instrumentsByExchange, dailyData, capable);
        }

        ThrowingThenDataStubClient(Map<String, Object> dailyData) {
            super(Map.of(), dailyData, true);
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode dailyBatch(String apiKey,
                                                                  List<String> symbols,
                                                                  int count,
                                                                  Long startMs, Long endMs) {
            // 首块恒抛（reset 形态）；其余块返回「该块实际请求的标的」数据——
            // 桩按 chunk 过滤，避免首块重试拿到尾块标的的假命中
            if (symbols.contains("800100.BJ")) {
                return new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(dailyData);
            }
            if (calls++ == 0) {
                throw com.cosine.stock.infrastructure.provider.tickflow.TickFlowException
                        .upstream(-1, "Connection reset");
            }
            return new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(Map.of());
        }
    }

    /** 恒抛桩（连接级 reset 形态）。 */
    private static final class AlwaysThrowingStubClient extends StubClient {
        AlwaysThrowingStubClient() {
            super(Map.of(), Map.of(), true);
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode dailyBatch(String apiKey,
                                                                  List<String> symbols,
                                                                  int count,
                                                                  Long startMs, Long endMs) {
            throw com.cosine.stock.infrastructure.provider.tickflow.TickFlowException
                    .upstream(-1, "Connection reset");
        }
    }
}
