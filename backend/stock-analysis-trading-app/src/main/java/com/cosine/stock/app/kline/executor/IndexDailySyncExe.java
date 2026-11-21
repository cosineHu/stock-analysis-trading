package com.cosine.stock.app.kline.executor;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.market.executor.IndexQuoteQryExe;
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
 * 指数数据面同步（checkpoint §三十三；上游 app/services/index_sync.py 对偶，
 * 「核心四只固定清单 + instruments 全量补充」口径）：
 * <pre>
 * syncInstruments(): SH/SZ/BJ × type=index（免费通道 /v1/exchanges/{ex}/instruments）
 *                    → 规范化（symbol/name/code/exchange/asset_type=index）
 *                    → instruments_index 单文件覆写；
 * syncDaily(days):   instruments_index 全量 symbol（空表回退核心四只固定清单——
 *                    upstream index_const 同口径）→ klines.batch → kline_index_daily
 *                    upsert（(symbol,date) 增量，重跑安全）。
 * </pre>
 * 指数无复权因子/停牌面（raw 直用）；enriched 不落独立表——指标由查询面现算
 * （{@link IndexDailyQryExe}，上游 get_index_daily「读取后即时计算通用指标」同法，
 * 本仓个股面同款），省一张 kline_index_enriched 窄表（诚实偏差记录）。
 * 解析复用 {@link TickFlowDailyNormalizer}（klines.batch 返回形状同源）。
 */
@Component
public class IndexDailySyncExe {

    private static final Logger log = LoggerFactory.getLogger(IndexDailySyncExe.class);

    public static final String PROVIDER_KEY = DailyKlineSyncExe.PROVIDER_KEY;
    static final String ENV_KEY = DailyKlineSyncExe.ENV_KEY;

    /** 沪深京三所（上游 _EXCHANGES 镜像）。 */
    static final List<String> EXCHANGES = List.of("SH", "SZ", "BJ");

    /** 指数日K同步批大小（上游 index_daily_batch_size 缺省 100 同值）。 */
    static final int BATCH_SIZE = 100;

    private final TickFlowClient client;
    private final TickFlowDailyNormalizer normalizer = new TickFlowDailyNormalizer();
    private final ParquetKlineRepository indexKline;
    private final ParquetInstrumentsRepository indexInstruments;
    private final SystemDataSourceKeys systemKeys;

    public IndexDailySyncExe(TickFlowClient client,
                             @Qualifier("parquetIndexKlineRepository") ParquetKlineRepository indexKline,
                             @Qualifier("parquetIndexInstrumentsRepository")
                             ParquetInstrumentsRepository indexInstruments,
                             SystemDataSourceKeys systemKeys) {
        this.client = client;
        this.indexKline = indexKline;
        this.indexInstruments = indexInstruments;
        this.systemKeys = systemKeys;
    }

    /** 分块重试退避（毫秒）——测试缝：单测置 {0,0} 免真睡。 */
    static long[] CHUNK_RETRY_BACKOFF_MS = {5_000, 15_000};

    /**
     * 指数标的目录同步（SH/SZ/BJ × index）；返回入库数（全空仅 WARN 不抛）。
     *
     * <p>[M30 修] 单所失败保留存量：upsert 是全量覆写语义，失败所若不回补存量行，
     * 一次网络抖动即把该所标的从目录整体抹除——syncDaily 随后按目录拉数，该所
     * 日K 从此断档（实证：2026-09-07 起 instrumentsByExchange(SH) 失败一次，
     * 222 只 SH 指数自目录蒸发，kline_index_daily 断档 55 个交易日）。修复后
     * 失败所存量行原样保留（可能含上游已删除残留——对日K同步无害，该所下次
     * 拉取成功即以 fresh 全量刷新）；成功所以 fresh 拉取为准。
     */
    public int syncInstruments() {
        String apiKey = resolveApiKey();
        List<ParquetInstrumentsRepository.InstrumentRow> rows = new ArrayList<>();
        List<String> failedExchanges = new ArrayList<>();
        for (String exchange : EXCHANGES) {
            com.fasterxml.jackson.databind.JsonNode data;
            try {
                data = client.instrumentsByExchange(apiKey, exchange, "index");
            } catch (RuntimeException e) {
                // 单所失败吞掉继续（上游 per-exchange try/except 1:1——总失败
                // = count 0 不抛，parity sweep / 管道面均不 500），但存量行须保留
                log.warn("instruments {}/index failed: {}", exchange, e.getMessage());
                failedExchanges.add(exchange);
                continue;
            }
            if (data == null || !data.isArray()) {
                continue;
            }
            for (var item : data) {
                String symbol = item.path("symbol").asText(null);
                if (symbol == null || symbol.isBlank()) {
                    continue;   // 无 symbol 行丢弃（上游 normalize 同口径）
                }
                rows.add(new ParquetInstrumentsRepository.InstrumentRow(
                        symbol,
                        item.path("name").asText(null) == null
                                ? symbol : item.path("name").asText(),
                        item.path("code").asText(null) == null
                                ? symbol.split("\\.")[0] : item.path("code").asText(),
                        item.path("exchange").asText(null) == null
                                ? exchange : item.path("exchange").asText(),
                        "index"));
            }
        }
        // [M30 修] 失败所存量行回补后再覆写：fresh 行覆盖同 symbol 旧行（成功所
        //  以上游为准），失败所存量原样保留；三所全失败且无存量 → 空表保持空表
        if (!failedExchanges.isEmpty()) {
            Map<String, ParquetInstrumentsRepository.InstrumentRow> merged =
                    new LinkedHashMap<>(indexInstruments.all());
            for (ParquetInstrumentsRepository.InstrumentRow r : rows) {
                merged.put(r.symbol(), r);
            }
            rows = new ArrayList<>(merged.values());
            log.warn("instruments 交换所失败 {} — 保留存量目录行后共 {} 只",
                    failedExchanges, rows.size());
        }
        indexInstruments.upsert(rows);
        if (rows.isEmpty()) {
            log.warn("指数标的目录为空（三所 instruments 均未返回 index 类型）");
        } else {
            log.info("指数标的目录同步完成: {} 只", rows.size());
        }
        return rows.size();
    }

    /**
     * 指数日K同步（days 自然日回看窗）：instruments_index 全量 symbol（空表先跑
     * instruments 同步，仍空 → 回退核心四只固定清单）；返回落盘行数。
     * 无 key（null）也执行——免费通道 + null-key klines 语义与上游一致。
     */
    public int syncDaily(int days) {
        // 能力闸（上游 _log_cap_unavailable 同语义）：无 kline.daily.batch 档位
        // → 跳过不抛（管道步失败语义留给真异常）
        if (!client.hasCapability(TickFlowClient.CAP_KLINE_DAILY_BATCH)) {
            log.info("指数/ETF 日K同步跳过：kline.daily.batch 能力未登记");
            return 0;
        }
        List<String> symbols = new ArrayList<>(indexInstruments.all().keySet());
        if (symbols.isEmpty()) {
            syncInstruments();
            symbols = new ArrayList<>(indexInstruments.all().keySet());
        }
        if (symbols.isEmpty()) {
            // 核心四只固定清单兜底（upstream index_const；无 instruments 面部署同可用）
            symbols = new ArrayList<>(IndexQuoteQryExe.CORE_INDEX_NAMES.keySet());
            log.info("instruments_index 为空，回退核心指数固定清单: {} 只", symbols.size());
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
            // 区间模式 count 上限 10000（上游 tickflow_provider.get_daily 同值）
            // 分块容错（31cc994f76 同型）：tickflow 连接级 reset（status=-1）实测
            // 可整夜连续出现并 10 次拖垮整步——每块自带 2 次退避重试（5s/15s），
            // 重试耗尽仍失败 → WARN 跳过该块继续后续块；全部块失败 → 仍抛
            // （fail-closed：不假成功，宁可步失败进 error_summary）。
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
                        log.warn("index daily chunk {}/{} 上游失败，退避重试({}): {}",
                                i / BATCH_SIZE + 1, chunks, attempt + 1, e.getMessage());
                        try {
                            Thread.sleep(CHUNK_RETRY_BACKOFF_MS[attempt]);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("index daily sync interrupted", ie);
                        }
                    }
                }
            }
            if (lastFailure != null) {
                failedChunks++;
                log.warn("index daily chunk {}/{} 重试耗尽仍失败，跳过该块: {}",
                        i / BATCH_SIZE + 1, chunks, lastFailure.getMessage());
                continue;
            }
            if (rows == null || rows.isEmpty()) {
                continue;
            }
            total += indexKline.upsert(rows);
            log.info("index daily synced: {}/{} chunks, +{} rows",
                    i / BATCH_SIZE + 1, chunks, rows.size());
        }
        if (failedChunks == chunks) {
            throw new IllegalStateException(
                    "index daily sync failed: all " + chunks + " chunks failed (upstream unreachable)");
        }
        return total;
    }

    /** SYSTEM 链 key 解析（DailyKlineSyncExe 同款：env 优先 → SYSTEM 池兜底 → null）。 */
    String resolveApiKey() {
        return GlobalKeyResolution.envThenPool(System.getenv(ENV_KEY),
                () -> systemKeys.plainValue(PROVIDER_KEY));
    }

    /** 查询便利（controller index_info 键）：symbol → 目录行（缺档空 Map）。 */
    public Map<String, ParquetInstrumentsRepository.InstrumentRow> instruments() {
        return new LinkedHashMap<>(indexInstruments.all());
    }
}
