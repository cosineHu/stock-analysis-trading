package com.cosine.stock.app.kline.executor;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MarketSessions;

import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowDailyNormalizer;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * ETF 日K同步（checkpoint §三十四；上游 sync_and_persist_etf_daily 对偶）：
 * instruments_etf（SH/SZ/BJ × type=etf 免费通道）→ klines.batch →
 * kline_etf_daily upsert（(symbol,date) 幂等，重跑安全）。
 *
 * <p><b>raw 直用（诚实边界）</b>：ETF 有分红/拆分复权面（上游 adj_factor_etf +
 * enriched 复权窄表），本仓 v1 只落 raw——消费方 {@code PaperMarketData}（模拟盘
 * 成交定价，bean 注释即「原始价」）按原始价撮合，上游 kline_etf_daily 原表同
 * 为原始价；复权 enriched 面随 ETF 看板票排期。能力闸与指数同步同款（无
 * kline.daily.batch 档 → 跳过 0 行不抛）。
 */
@Component
public class EtfDailySyncExe {

    private static final Logger log = LoggerFactory.getLogger(EtfDailySyncExe.class);

    static final List<String> EXCHANGES = List.of("SH", "SZ", "BJ");
    static final int BATCH_SIZE = 100;

    private final TickFlowClient client;
    private final TickFlowDailyNormalizer normalizer = new TickFlowDailyNormalizer();
    private final ParquetKlineRepository etfKline;
    private final ParquetInstrumentsRepository etfInstruments;
    private final SystemDataSourceKeys systemKeys;

    public EtfDailySyncExe(TickFlowClient client,
                           @Qualifier("parquetEtfKlineRepository") ParquetKlineRepository etfKline,
                           @Qualifier("parquetEtfInstrumentsRepository")
                           ParquetInstrumentsRepository etfInstruments,
                           SystemDataSourceKeys systemKeys) {
        this.client = client;
        this.etfKline = etfKline;
        this.etfInstruments = etfInstruments;
        this.systemKeys = systemKeys;
    }

    /**
     * ETF 标的目录同步（SH/SZ/BJ × etf）；返回入库数（全空仅 WARN 不抛）。
     *
     * <p>[M30 修] 单所失败保留存量（与 {@link IndexDailySyncExe} 同修同因）：
     * upsert 全量覆写语义下，失败所若不回补存量行，一次网络抖动即把该所标的
     * 从目录整体抹除，日K 随之断档。失败所存量原样保留、成功以 fresh 为准。
     */
    public int syncInstruments() {
        String apiKey = resolveApiKey();
        List<ParquetInstrumentsRepository.InstrumentRow> rows = new ArrayList<>();
        List<String> failedExchanges = new ArrayList<>();
        for (String exchange : EXCHANGES) {
            com.fasterxml.jackson.databind.JsonNode data;
            try {
                data = client.instrumentsByExchange(apiKey, exchange, "etf");
            } catch (RuntimeException e) {
                log.warn("instruments {}/etf failed: {}", exchange, e.getMessage());
                failedExchanges.add(exchange);
                continue;
            }
            if (data == null || !data.isArray()) {
                continue;
            }
            for (var item : data) {
                String symbol = item.path("symbol").asText(null);
                if (symbol == null || symbol.isBlank()) {
                    continue;
                }
                rows.add(new ParquetInstrumentsRepository.InstrumentRow(
                        symbol,
                        item.path("name").asText(null) == null
                                ? symbol : item.path("name").asText(),
                        item.path("code").asText(null) == null
                                ? symbol.split("\\.")[0] : item.path("code").asText(),
                        item.path("exchange").asText(null) == null
                                ? exchange : item.path("exchange").asText(),
                        "etf"));
            }
        }
        // [M30 修] 失败所存量行回补后再覆写
        if (!failedExchanges.isEmpty()) {
            Map<String, ParquetInstrumentsRepository.InstrumentRow> merged =
                    new LinkedHashMap<>(etfInstruments.all());
            for (ParquetInstrumentsRepository.InstrumentRow r : rows) {
                merged.put(r.symbol(), r);
            }
            rows = new ArrayList<>(merged.values());
            log.warn("instruments 交换所失败 {} — 保留存量目录行后共 {} 只",
                    failedExchanges, rows.size());
        }
        etfInstruments.upsert(rows);
        if (rows.isEmpty()) {
            log.warn("ETF 标的目录为空（三所 instruments 均未返回 etf 类型）");
        } else {
            log.info("ETF 标的目录同步完成: {} 只", rows.size());
        }
        return rows.size();
    }

    /**
     * ETF 日K同步（days 自然日回看窗）：instruments_etf 全量 symbol（空表先跑
     * instruments 同步，仍空 → 0 行——ETF 无固定清单语义，不回退不造数）。
     */
    public int syncDaily(int days) {
        if (!client.hasCapability(TickFlowClient.CAP_KLINE_DAILY_BATCH)) {
            log.info("ETF 日K同步跳过：kline.daily.batch 能力未登记");
            return 0;
        }
        List<String> symbols = new ArrayList<>(etfInstruments.all().keySet());
        if (symbols.isEmpty()) {
            syncInstruments();
            symbols = new ArrayList<>(etfInstruments.all().keySet());
        }
        if (symbols.isEmpty()) {
            return 0;
        }
        symbols.sort(String::compareTo);
        String apiKey = resolveApiKey();
        long endMs = System.currentTimeMillis();
        // M60（M52 同款口径）：拉取窗口起点北京时间今日（UTC 容器差一天）
        long startMs = MarketSessions.cnToday().minusDays(Math.max(days, 1))
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();

        int total = 0;
        int chunks = (symbols.size() + BATCH_SIZE - 1) / BATCH_SIZE;
        int failedChunks = 0;
        for (int i = 0; i < symbols.size(); i += BATCH_SIZE) {
            List<String> chunk = symbols.subList(i, Math.min(i + BATCH_SIZE, symbols.size()));
            // 分块容错（IndexDailySyncExe 同型）：每块 2 次退避重试，耗尽仍失败
            // → WARN 跳过该块；全部块失败 → 仍抛（fail-closed）。退避时长走
            // IndexDailySyncExe.CHUNK_RETRY_BACKOFF_MS（同缝同值）。
            List<KlineRow> rows = null;
            RuntimeException lastFailure = null;
            for (int attempt = 0; attempt <= 2; attempt++) {
                try {
                    rows = normalizer.normalize(
                            client.dailyBatch(apiKey, chunk, 10000, startMs, endMs));
                    lastFailure = null;
                    break;
                } catch (RuntimeException e) {
                    lastFailure = e;
                    if (attempt < 2) {
                        log.warn("ETF daily chunk {}/{} 上游失败，退避重试({}): {}",
                                i / BATCH_SIZE + 1, chunks, attempt + 1, e.getMessage());
                        try {
                            Thread.sleep(IndexDailySyncExe.CHUNK_RETRY_BACKOFF_MS[attempt]);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("ETF daily sync interrupted", ie);
                        }
                    }
                }
            }
            if (lastFailure != null) {
                failedChunks++;
                log.warn("ETF daily chunk {}/{} 重试耗尽仍失败，跳过该块: {}",
                        i / BATCH_SIZE + 1, chunks, lastFailure.getMessage());
                continue;
            }
            if (rows == null || rows.isEmpty()) {
                continue;
            }
            total += etfKline.upsert(rows);
        }
        if (failedChunks == chunks) {
            throw new IllegalStateException(
                    "ETF daily sync failed: all " + chunks + " chunks failed (upstream unreachable)");
        }
        log.info("ETF daily synced: {} symbols, +{} rows", symbols.size(), total);
        return total;
    }

    /** SYSTEM 链 key 解析（DailyKlineSyncExe 同款：env 优先 → SYSTEM 池兜底 → null）。 */
    String resolveApiKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(DailyKlineSyncExe.ENV_KEY),
                () -> systemKeys.plainValue(DailyKlineSyncExe.PROVIDER_KEY));
    }
}
