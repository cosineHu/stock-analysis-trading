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
 * ETF 日K同步（checkpoint §三十四；镜像 IndexDailySyncExeTest 三例 +
 * 「无固定清单不回退」判别例）。TickFlowClient 匿名子类桩（无网络）。
 */
class EtfDailySyncExeTest {

    @TempDir
    java.nio.file.Path dir;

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

    private record Rig(EtfDailySyncExe exe, ParquetKlineRepository etfKline,
                       ParquetInstrumentsRepository etfInstruments) {
    }

    private Rig rig(TickFlowClient client) {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetKlineRepository etfKline =
                new ParquetKlineRepository(props.getDir(), "kline_etf_daily");
        ParquetInstrumentsRepository etfInstruments =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf");
        return new Rig(new EtfDailySyncExe(client, etfKline, etfInstruments, emptyKeys()),
                etfKline, etfInstruments);
    }

    @Test
    void syncInstrumentsNormalizesAndPersistsEtfType() {
        Rig rig = rig(new StubClient(
                Map.of("SH", List.of(Map.of("symbol", "510300.SH", "name", "沪深300ETF")),
                       "SZ", List.of(), "BJ", List.of()),
                Map.of(), true));
        assertThat(rig.exe().syncInstruments()).isEqualTo(1);
        var row = rig.etfInstruments().all().get("510300.SH");
        assertThat(row.name()).isEqualTo("沪深300ETF");
        assertThat(row.type()).isEqualTo("etf");
    }

    /** [M30 修] 单所失败保留存量（与 IndexDailySyncExe 同修同因）。 */
    @Test
    void syncInstrumentsRetainsExistingRowsOnExchangeFailure() {
        Rig rig = rig(new StubClient(
                Map.of("SZ", List.of(Map.of("symbol", "159915.SZ", "name", "创业板ETF")),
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
        rig.etfInstruments().upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "510300.SH", "沪深300ETF", "510300", "SH", "etf")));
        // 入库 = SZ fresh 1 + SH 存量 1（修复前 = 1，SH 被覆写抹除）
        assertThat(rig.exe().syncInstruments()).isEqualTo(2);
        assertThat(rig.etfInstruments().all()).containsKeys("510300.SH", "159915.SZ");
    }

    @Test
    void syncDailyEmptyInstrumentsYieldsZeroWithoutFallback() {
        // ETF 无固定清单语义：两轮同步后目录仍空 → 0 行（不回退不造数）
        Rig rig = rig(new StubClient(Map.of(), Map.of(), true));
        assertThat(rig.exe().syncDaily(30)).isZero();
        assertThat(rig.etfKline().partitionDatesDesc()).isEmpty();
    }

    @Test
    void capabilityGateSkipsWithoutClientCalls() {
        Rig rig = rig(new StubClient(Map.of(), Map.of(), false));
        assertThat(rig.exe().syncDaily(30)).isZero();
        assertThat(rig.etfKline().partitionDatesDesc()).isEmpty();
    }

    @Test
    void dailyUpsertIsIdempotentOnRerun() {
        Rig rig = rig(new StubClient(Map.of("SH", List.of(
                Map.of("symbol", "510300.SH", "name", "沪深300ETF"))), Map.of(
                "510300.SH", Map.of(
                        "timestamp", List.of(1767225600000L, 1767312000000L),
                        "open", List.of(4.1, 4.12), "high", List.of(4.2, 4.22),
                        "low", List.of(4.05, 4.08), "close", List.of(4.15, 4.18),
                        "volume", List.of(100000, 110000),
                        "amount", List.of(415000.0, 418000.0))), true));
        rig.exe().syncInstruments();
        rig.exe().syncDaily(30);
        rig.exe().syncDaily(30);
        // 幂等锚：重复 upsert 行数守恒（两行不翻倍——(symbol,date) 去重）
        assertThat(rig.etfKline().readDaily("510300.SH", LocalDate.of(2025, 12, 1),
                LocalDate.of(2026, 12, 31))).hasSize(2);
    }
}
