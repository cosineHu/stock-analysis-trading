package com.cosine.stock.app.realtime.executor;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.cosine.stock.app.kline.executor.AssetTypeResolver;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.market.RateLimitRule;
import com.cosine.stock.domain.market.RateLimitTierTable;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分钟K查询资产分表路由（checkpoint §三十六）：etf symbol 回源落 kline_etf_minute、
 * 读取走同表（互不串面）；range 同路由；目录缺档 → 个股表（诚实缺目录）。
 * TickFlowClient 匿名子类桩（无网络纪律）。
 */
class MinuteKlineQryExeRoutingTest {

    static final ZoneId CN = ZoneId.of("Asia/Shanghai");
    static final LocalDate DAY = LocalDate.of(2026, 7, 9);
    static final String ETF_SYMBOL = "510300.SH";

    @TempDir
    java.nio.file.Path dir;

    /** 桩客户端：分钟K返回脚本化 compact 列形状（{symbol: {timestamp/open/...}}）。 */
    private static final class StubClient extends TickFlowClient {
        StubClient() {
            super(null, null, "none", null);
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode minuteBatch(String apiKey,
                                                                   List<String> symbols,
                                                                   int count,
                                                                   Long startMs, Long endMs) {
            ObjectMapper mapper = new ObjectMapper();
            var data = mapper.createObjectNode();
            for (String symbol : symbols) {
                var node = data.putObject(symbol);
                var ts = node.putArray("timestamp");
                var open = node.putArray("open");
                var high = node.putArray("high");
                var low = node.putArray("low");
                var close = node.putArray("close");
                var volume = node.putArray("volume");
                var amount = node.putArray("amount");
                long base = DAY.atStartOfDay(CN).plusMinutes(570).toInstant().toEpochMilli();
                for (int i = 0; i < 3; i++) {
                    ts.add(base + i * 60_000L);
                    open.add(4.0 + i * 0.01);
                    high.add(4.02 + i * 0.01);
                    low.add(3.99 + i * 0.01);
                    close.add(4.01 + i * 0.01);
                    volume.add(100_000.0 + i);
                    amount.add(400_000.0 + i);
                }
            }
            return data;
        }

        @Override
        public boolean hasCapability(String capability) {
            return TickFlowClient.CAP_KLINE_MINUTE_BATCH.equals(capability);
        }
    }

    private record Rig(MinuteKlineQryExe exe, ParquetMinuteKlineRepository stockRepo,
                       ParquetMinuteKlineRepository etfRepo,
                       ParquetInstrumentsRepository etfInstruments,
                       ParquetAdjFactorRepository stockAdj,
                       ParquetAdjFactorRepository etfAdj) {
    }

    private Rig rig() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetMinuteKlineRepository stockRepo =
                new ParquetMinuteKlineRepository(props.getDir());
        ParquetMinuteKlineRepository etfRepo =
                new ParquetMinuteKlineRepository(props.getDir(), "kline_etf_minute");
        ParquetInstrumentsRepository etfInstruments =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf");
        ParquetInstrumentsRepository indexInstruments =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_index");
        ParquetAdjFactorRepository stockAdj =
                new ParquetAdjFactorRepository(props.getDir());
        ParquetAdjFactorRepository etfAdj =
                new ParquetAdjFactorRepository(props.getDir(), "adj_factor_etf");
        RateLimitTierTable tiers = RateLimitTierTable.of(Map.of(
                "test", Map.of(TickFlowClient.CAP_KLINE_MINUTE_BATCH,
                        new RateLimitRule(30, 100))));
        TickFlowClient client = new TickFlowClient(null, tiers, "test", Clock.system(CN)) {
            @Override
            public com.fasterxml.jackson.databind.JsonNode minuteBatch(String apiKey,
                                                                       List<String> symbols,
                                                                       int count,
                                                                       Long startMs, Long endMs) {
                return new StubClient().minuteBatch(apiKey, symbols, count, startMs, endMs);
            }

            @Override
            public boolean hasCapability(String capability) {
                return TickFlowClient.CAP_KLINE_MINUTE_BATCH.equals(capability);
            }
        };
        MinuteKlineQryExe exe = new MinuteKlineQryExe(client, stockRepo, etfRepo,
                new AssetTypeResolver(etfInstruments, indexInstruments),
                stockAdj, etfAdj,
                (userId, providerKey) -> Optional.empty(),
                new UserContextResolver(null) {
                    @Override
                    public long currentUserId() {
                        return 0L;
                    }
                });
        return new Rig(exe, stockRepo, etfRepo, etfInstruments, stockAdj, etfAdj);
    }

    @Test
    void etfSymbolPersistsToAndReadsFromEtfTable() {
        Rig rig = rig();
        rig.etfInstruments().upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                ETF_SYMBOL, "沪深300ETF", "510300", "SH", "etf")));

        MinuteKlineQryExe.Result result =
                rig.exe().batch(List.of(ETF_SYMBOL), DAY, false, null);
        assertThat(result.data().get(ETF_SYMBOL)).hasSize(3);
        // 落表分路由：etf 表有分区，个股表为空
        assertThat(rig.etfRepo().partitionDatesDesc()).isNotEmpty();
        assertThat(rig.stockRepo().partitionDatesDesc()).isEmpty();
        // prefer_local 二次查询命中 etf 表
        MinuteKlineQryExe.Result local =
                rig.exe().batch(List.of(ETF_SYMBOL), DAY, true, null);
        assertThat(local.fullMinuteLocal()).isTrue();
        assertThat(local.data().get(ETF_SYMBOL)).hasSize(3);
    }

    @Test
    void rangeRoutesToEtfTable() {
        Rig rig = rig();
        rig.etfInstruments().upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                ETF_SYMBOL, "沪深300ETF", "510300", "SH", "etf")));
        rig.exe().batch(List.of(ETF_SYMBOL), DAY, false, null);

        List<MinuteKlineQryExe.Session> sessions = rig.exe().range(ETF_SYMBOL, 5);
        assertThat(sessions).hasSize(1);
        assertThat(sessions.get(0).date()).isEqualTo(DAY.toString());
        assertThat(sessions.get(0).rows()).hasSize(3);
    }

    @Test
    void unknownDirectoryFallsBackToStockTable() {
        // 目录缺档（未同步部署）→ stock 表（诚实缺目录；不误落 etf 表）
        Rig rig = rig();
        rig.exe().batch(List.of(ETF_SYMBOL), DAY, false, null);
        assertThat(rig.stockRepo().partitionDatesDesc()).isNotEmpty();
        assertThat(rig.etfRepo().partitionDatesDesc()).isEmpty();
    }

    // --------------------------------- 读侧复权投影（checkpoint §三十七）

    @Test
    void projectionAppliesOnReadButFactsStayRaw() {
        Rig rig = rig();
        rig.etfInstruments().upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                ETF_SYMBOL, "沪深300ETF", "510300", "SH", "etf")));
        // 除权日在「明日」（行日之后）→ 行日 ratio = 1/0.5 = 2 → 价格/amount ×2
        rig.etfAdj().upsert(List.of(new com.cosine.stock.domain.market.adjustment.AdjustmentFactor(
                ETF_SYMBOL, DAY.plusDays(1), 0.5)));

        MinuteKlineQryExe.Result result =
                rig.exe().batch(List.of(ETF_SYMBOL), DAY, false, null);
        List<com.cosine.stock.domain.market.MinuteKlineRow> rows =
                result.data().get(ETF_SYMBOL);
        assertThat(rows.get(0).close()).isEqualTo(4.01 * 2);        // 价格 ×2
        assertThat(rows.get(0).high()).isEqualTo(4.02 * 2);
        assertThat(rows.get(0).volume()).isEqualTo(100_000.0);      // volume 不动
        assertThat(rows.get(0).amount()).isEqualTo(400_000.0 * 2);  // amount 同乘

        // 落盘事实层原始价不被改写（投影只发生在读路径）
        List<com.cosine.stock.domain.market.MinuteKlineRow> rawStored =
                rig.etfRepo().readDay(ETF_SYMBOL, DAY);
        assertThat(rawStored.get(0).close()).isEqualTo(4.01);

        // range 同投影
        List<MinuteKlineQryExe.Session> sessions = rig.exe().range(ETF_SYMBOL, 5);
        assertThat(sessions.get(0).rows().get(0).close()).isEqualTo(4.01 * 2);
    }

    @Test
    void noFactorsYieldsIdentityProjection() {
        // 无因子（当日短路/指数面/无事件标的）→ 原样输出（ratio=1 恒等）
        Rig rig = rig();
        rig.etfInstruments().upsert(List.of(new ParquetInstrumentsRepository.InstrumentRow(
                ETF_SYMBOL, "沪深300ETF", "510300", "SH", "etf")));
        MinuteKlineQryExe.Result result =
                rig.exe().batch(List.of(ETF_SYMBOL), DAY, false, null);
        assertThat(result.data().get(ETF_SYMBOL).get(0).close()).isEqualTo(4.01);
    }

    // --------------------------------- 回源失败降级（M154 bf7766918）

    @Test
    void providerFailureDegradesSymbolIntoTruncated() {
        // 单只回源失败（限速）→ 该标的空行入 truncated、不 500；其余标的照常返回
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        ParquetMinuteKlineRepository stockRepo = new ParquetMinuteKlineRepository(props.getDir());
        ParquetMinuteKlineRepository etfRepo =
                new ParquetMinuteKlineRepository(props.getDir(), "kline_etf_minute");
        ParquetInstrumentsRepository etfInstruments =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_etf");
        ParquetInstrumentsRepository indexInstruments =
                new ParquetInstrumentsRepository(props.getDir(), "instruments_index");
        ParquetAdjFactorRepository stockAdj = new ParquetAdjFactorRepository(props.getDir());
        ParquetAdjFactorRepository etfAdj =
                new ParquetAdjFactorRepository(props.getDir(), "adj_factor_etf");
        RateLimitTierTable tiers = RateLimitTierTable.of(Map.of(
                "test", Map.of(TickFlowClient.CAP_KLINE_MINUTE_BATCH,
                        new RateLimitRule(30, 100))));
        TickFlowClient partiallyFailing = new TickFlowClient(null, tiers, "test", Clock.system(CN)) {
            @Override
            public com.fasterxml.jackson.databind.JsonNode minuteBatch(String apiKey,
                                                                       List<String> symbols,
                                                                       int count,
                                                                       Long startMs, Long endMs) {
                if (symbols.contains("600001.SH")) {
                    throw com.cosine.stock.infrastructure.provider.tickflow.TickFlowException
                            .rateLimited(Clock.system(CN).instant(), "test",
                                    TickFlowClient.CAP_KLINE_MINUTE_BATCH);
                }
                return new StubClient().minuteBatch(apiKey, symbols, count, startMs, endMs);
            }

            @Override
            public boolean hasCapability(String capability) {
                return TickFlowClient.CAP_KLINE_MINUTE_BATCH.equals(capability);
            }
        };
        MinuteKlineQryExe exe = new MinuteKlineQryExe(partiallyFailing, stockRepo, etfRepo,
                new AssetTypeResolver(etfInstruments, indexInstruments),
                stockAdj, etfAdj,
                (userId, providerKey) -> Optional.empty(),
                new UserContextResolver(null) {
                    @Override
                    public long currentUserId() {
                        return 0L;
                    }
                });

        MinuteKlineQryExe.Result result =
                exe.batch(List.of("600001.SH", "000002.SZ"), DAY, false, null);
        assertThat(result.truncated()).containsExactly("600001.SH");
        assertThat(result.data().get("600001.SH")).isEmpty();          // 失败标的空行
        assertThat(result.data().get("000002.SZ")).hasSize(3);         // 其余照常
    }
}
