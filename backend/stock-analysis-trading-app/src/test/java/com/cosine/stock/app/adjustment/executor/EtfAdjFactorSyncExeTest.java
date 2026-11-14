package com.cosine.stock.app.adjustment.executor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ETF 复权因子同步（checkpoint §三十五；镜像 IndexDailySyncExeTest 桩法）：
 * 能力闸跳过 / 空目录 0 行 / ex_factors 归一落盘 adj_factor_etf / 分块失败保旧。
 * TickFlowClient 匿名子类桩（无网络——测试不触外网纪律）。
 */
class EtfAdjFactorSyncExeTest {

    @TempDir
    java.nio.file.Path dir;

    /** 桩客户端：ex_factors 返回脚本化形状（{symbol: [{trade_date, ex_factor}]}）。 */
    private static final class StubClient extends TickFlowClient {
        final Map<String, List<Map<String, Object>>> exFactorsBySymbol;
        final boolean capable;
        final boolean failChunk;

        StubClient(Map<String, List<Map<String, Object>>> exFactorsBySymbol,
                   boolean capable, boolean failChunk) {
            super(null, null, "none", null);
            this.exFactorsBySymbol = exFactorsBySymbol;
            this.capable = capable;
            this.failChunk = failChunk;
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode adjFactorsBatch(
                String apiKey, List<String> symbols, Long startMs, Long endMs) {
            if (failChunk) {
                throw new IllegalStateException("network unreachable");
            }
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var data = mapper.createObjectNode();
            for (String symbol : symbols) {
                var arr = data.putArray(symbol);
                for (Map<String, Object> row :
                        exFactorsBySymbol.getOrDefault(symbol, List.of())) {
                    var node = arr.addObject();
                    node.put("trade_date", String.valueOf(row.get("trade_date")));
                    node.put("ex_factor", ((Number) row.get("ex_factor")).doubleValue());
                }
            }
            return data;
        }

        @Override
        public boolean hasCapability(String capability) {
            return capable;
        }
    }

    private SystemDataSourceKeys emptyKeys() {
        return provider -> Optional.empty();
    }

    private ParquetInstrumentsRepository etfInstruments() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new ParquetInstrumentsRepository(props.getDir(), "instruments_etf");
    }

    private ParquetAdjFactorRepository etfFactors() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new ParquetAdjFactorRepository(props.getDir(), "adj_factor_etf");
    }

    @Test
    void capabilityGateSkipsWithoutClientCalls() {
        EtfAdjFactorSyncExe exe = new EtfAdjFactorSyncExe(
                new StubClient(Map.of(), false, false), etfFactors(), etfInstruments(),
                emptyKeys());
        assertThat(exe.sync()).isZero();
        assertThat(etfFactors().readAllGroupedBySymbol()).isEmpty();
    }

    @Test
    void emptyInstrumentsYieldsZero() {
        EtfAdjFactorSyncExe exe = new EtfAdjFactorSyncExe(
                new StubClient(Map.of(), true, false), etfFactors(), etfInstruments(),
                emptyKeys());
        assertThat(exe.sync()).isZero();
    }

    @Test
    void exFactorsNormalizeIntoEtfStore() {
        ParquetInstrumentsRepository instruments = etfInstruments();
        instruments.upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "510300.SH", "沪深300ETF", "510300", "SH", "etf")));
        Map<String, List<Map<String, Object>>> data = Map.of("510300.SH", List.of(
                Map.of("trade_date", "2026-07-10", "ex_factor", 0.987),
                Map.of("trade_date", "2025-01-15", "ex_factor", 0.995)));
        EtfAdjFactorSyncExe exe = new EtfAdjFactorSyncExe(
                new StubClient(data, true, false), etfFactors(), instruments, emptyKeys());
        int rows = exe.sync();
        assertThat(rows).isEqualTo(2);
        Map<String, List<AdjustmentFactor>> stored = etfFactors().readAllGroupedBySymbol();
        assertThat(stored).containsKey("510300.SH");
        assertThat(stored.get("510300.SH")).hasSize(2);
        assertThat(stored.get("510300.SH").get(0).exFactor()).isEqualTo(0.995);
    }

    @Test
    void failedChunkKeepsOldFactors() {
        ParquetInstrumentsRepository instruments = etfInstruments();
        instruments.upsert(List.of(
                new ParquetInstrumentsRepository.InstrumentRow(
                        "510300.SH", "沪深300ETF", "510300", "SH", "etf"),
                new ParquetInstrumentsRepository.InstrumentRow(
                        "510500.SH", "中证500ETF", "510500", "SH", "etf")));
        ParquetAdjFactorRepository factors = etfFactors();
        factors.upsert(List.of(new AdjustmentFactor("510300.SH",
                java.time.LocalDate.of(2026, 1, 1), 0.99)));
        // 单分块整体失败（目录 < CHUNK_SIZE 50）→ 保旧因子不抛（上游 WARN 可见同语义）
        EtfAdjFactorSyncExe exe = new EtfAdjFactorSyncExe(
                new StubClient(Map.of(), true, true), factors, instruments, emptyKeys());
        assertThat(exe.sync()).isZero();
        assertThat(factors.readAllGroupedBySymbol().get("510300.SH")).hasSize(1);
    }
}
