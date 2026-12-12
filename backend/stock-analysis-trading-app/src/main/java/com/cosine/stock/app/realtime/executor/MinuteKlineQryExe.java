package com.cosine.stock.app.realtime.executor;

import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.data.DataSet;
import com.cosine.stock.domain.data.ProviderRoute;
import com.cosine.stock.domain.data.ProviderRouting;
import com.cosine.stock.domain.market.InstrumentTable;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowException;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowMinuteNormalizer;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 分钟K批量查询（票12）：api-contract §2.3 POST /api/kline/minute-batch。
 * MINUTE_KLINE=TickFlow 独有（路由矩阵 fail-fast 校验）。
 * prefer_local → 本地 Parquet 优先，命中即不回源；未命中回源拉取并落盘。
 * since 增量：只回 datetime >= since 的行（含形成中动态最后一根）。
 *
 * <p><b>资产分表路由（checkpoint §三十六）</b>：{@link com.cosine.stock.app.kline.executor.AssetTypeResolver}
 * 目录判定 → etf symbol 读写 kline_etf_minute 分表（上游 get_minute_batch
 * asset_type 拆分同语义；指数无上游分钟表——目录判 index 亦落空面），stock
 * 现行为不变。
 *
 * <p><b>读侧复权投影（checkpoint §三十七）</b>：事实层原始价（拉取 adjust=none）
 * + 输出投影 {@link com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator#adjustMinuteRows}
 * （价格/amount × cum(D)/total，volume 不动，ratio=1 短路）——上游 minute_adjust
 * 三层架构同构；因子按资产面取 adj_factor / adj_factor_etf，指数面无因子恒等。
 * （票19「raw 直用」边界自此翻面：读取侧投影后展示与上游一致，落盘事实层不动。）
 */
@Component
public class MinuteKlineQryExe {

    static final String ENV_TICKFLOW_KEY = "TICKFLOW_API_KEY";
    /** 单日 A 股分钟K上限（4 小时 × 60）。 */
    static final int MAX_MINUTES_PER_DAY = 240;

    private static final Logger log =
            LoggerFactory.getLogger(MinuteKlineQryExe.class);

    private final TickFlowClient tickFlow;
    private final ParquetMinuteKlineRepository repository;
    private final ParquetMinuteKlineRepository etfRepository;
    private final com.cosine.stock.app.kline.executor.AssetTypeResolver assetTypeResolver;
    private final com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository adjFactorRepository;
    private final com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository etfAdjFactorRepository;
    private final UserSecretProvider userSecrets;
    private final UserContextResolver userContext;
    private final TickFlowMinuteNormalizer normalizer = new TickFlowMinuteNormalizer();

    public MinuteKlineQryExe(TickFlowClient tickFlow, ParquetMinuteKlineRepository repository,
                             @org.springframework.beans.factory.annotation.Qualifier("parquetEtfMinuteKlineRepository")
                             ParquetMinuteKlineRepository etfRepository,
                             com.cosine.stock.app.kline.executor.AssetTypeResolver assetTypeResolver,
                             com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository adjFactorRepository,
                             @org.springframework.beans.factory.annotation.Qualifier("parquetEtfAdjFactorRepository")
                             com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository etfAdjFactorRepository,
                             UserSecretProvider userSecrets, UserContextResolver userContext) {
        this.tickFlow = tickFlow;
        this.repository = repository;
        this.etfRepository = etfRepository;
        this.assetTypeResolver = assetTypeResolver;
        this.adjFactorRepository = adjFactorRepository;
        this.etfAdjFactorRepository = etfAdjFactorRepository;
        this.userSecrets = userSecrets;
        this.userContext = userContext;
    }

    /** 资产分表路由：etf → kline_etf_minute，其余（stock/index）→ 个股面。 */
    private ParquetMinuteKlineRepository repoFor(String thscode) {
        return com.cosine.stock.app.kline.executor.AssetTypeResolver.ETF
                .equals(assetTypeResolver.resolve(thscode)) ? etfRepository : repository;
    }

    /** 读侧复权投影因子：etf 面 → adj_factor_etf；index → 空（无复权面恒等）；
     * stock → adj_factor（目录缺档 = stock 缺省面）。 */
    private List<com.cosine.stock.domain.market.adjustment.AdjustmentFactor> factorsFor(
            String thscode) {
        String assetType = assetTypeResolver.resolve(thscode);
        if (com.cosine.stock.app.kline.executor.AssetTypeResolver.INDEX.equals(assetType)) {
            return List.of();
        }
        return com.cosine.stock.app.kline.executor.AssetTypeResolver.ETF.equals(assetType)
                ? etfAdjFactorRepository.read(thscode)
                : adjFactorRepository.read(thscode);
    }

    public Result batch(List<String> symbols, LocalDate date, boolean preferLocal, LocalDateTime since) {
        if (ProviderRouting.route(DataSet.MINUTE_KLINE)
                != ProviderRoute.TICKFLOW_ONLY) {
            throw new IllegalStateException("MINUTE_KLINE route changed: tickflow-only contract violated");
        }
        LocalDate targetDate = date != null ? date : LocalDate.now(ZoneId.of("Asia/Shanghai"));
        Map<String, List<MinuteKlineRow>> data = new LinkedHashMap<>();
        List<String> truncated = new ArrayList<>();
        boolean allLocal = true;
        for (String symbol : InstrumentTable.of(symbols).thscodes()) {
            List<MinuteKlineRow> rows = preferLocal
                    ? repoFor(symbol).readDay(symbol, targetDate)
                    : List.of();
            if (rows.isEmpty()) {
                allLocal = false;
                try {
                    rows = fetchAndPersist(symbol, targetDate);
                } catch (TickFlowException e) {
                    // 回源失败降级（上游 bf7766918：捕 ProviderRequestError 保留本地
                    // 快照 + truncated 标记）——单只限速/网络失败不再 500 废掉整批，
                    // 其余标的照常返回，失败标的如实空行入 truncated
                    log.warn("minute-batch 回源失败({}), 降级空行并标记 truncated: {}",
                            symbol, e.getMessage());
                    rows = List.of();
                    truncated.add(symbol);
                }
            }
            // 读侧复权投影（§三十七）：事实层原始价 → 输出前复权（volume 不动）
            rows = com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator
                    .adjustMinuteRows(rows, factorsFor(symbol));
            data.put(symbol, filterSince(rows, since));
        }
        return new Result(data, allLocal && preferLocal, since != null, List.copyOf(truncated));
    }

    /**
     * 最近 N 个有本地分区的分时交易日会话（升序，票19 GET /api/kline/minute-range）。
     * 与 TSP 语义一致仅读本地（响应 source: 'local'|'none'），不回源。
     */
    public List<Session> range(String symbol, int days) {
        String thscode = Thscode.normalize(symbol);
        ParquetMinuteKlineRepository repo = repoFor(thscode);
        List<com.cosine.stock.domain.market.adjustment.AdjustmentFactor> factors =
                factorsFor(thscode);
        List<Session> sessions = new ArrayList<>();
        for (LocalDate date : repo.partitionDatesDesc()) {
            if (sessions.size() >= days) {
                break;
            }
            List<MinuteKlineRow> rows = repo.readDay(thscode, date);
            if (rows.isEmpty()) {
                continue;
            }
            // 读侧复权投影（§三十七）：单日会话一次 ratio（同日行共享）
            rows = com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator
                    .adjustMinuteRows(rows, factors);
            sessions.add(new Session(date.toString(), null, rows));
        }
        Collections.reverse(sessions);
        return sessions;
    }

    /** 回源单标的当日分钟K → Parquet 落盘 → 读回（按 (symbol,ts_ms) 去重合并）。 */
    private List<MinuteKlineRow> fetchAndPersist(String thscode, LocalDate date) {
        // 档位预检（用户反馈 2026-09-13）：none/free 档无 kline.minute.batch 能力，
        // 诚实空面（source=none）而非 fail-closed 500——分钟K为付费档能力
        if (!tickFlow.hasCapability(TickFlowClient.CAP_KLINE_MINUTE_BATCH)) {
            log.info("minute kline unavailable: tier lacks {}（免费档诚实空面）",
                    TickFlowClient.CAP_KLINE_MINUTE_BATCH);
            return List.of();
        }
        ZoneId cn = ZoneId.of("Asia/Shanghai");
        long startMs = date.atStartOfDay(cn).toInstant().toEpochMilli();
        long endMs = date.plusDays(1).atStartOfDay(cn).toInstant().toEpochMilli() - 1;
        var raw = tickFlow.minuteBatch(apiKey(), List.of(thscode), MAX_MINUTES_PER_DAY, startMs, endMs);
        List<MinuteKlineRow> rows = normalizer.normalize(raw);
        if (!rows.isEmpty()) {
            repoFor(thscode).upsert(rows);
        }
        return rows;
    }

    private static List<MinuteKlineRow> filterSince(List<MinuteKlineRow> rows, LocalDateTime since) {
        if (since == null) {
            return rows;
        }
        List<MinuteKlineRow> filtered = new ArrayList<>();
        for (MinuteKlineRow r : rows) {
            if (!r.datetime().isBefore(since)) {
                filtered.add(r);
            }
        }
        return filtered;
    }

    private String apiKey() {
        try {
            Optional<String> userKey = userSecrets.plainValue(userContext.currentUserId(), "tickflow");
            if (userKey.isPresent()) {
                return userKey.get();
            }
        } catch (RuntimeException ignored) {
            // 无用户上下文（后台任务）→ 环境变量
        }
        return System.getenv(ENV_TICKFLOW_KEY);
    }

    /**
     * @param fullMinuteLocal 本次响应全部命中本地（prefer_local 生效且未回源）
     * @param incremental     since 增量模式
     * @param truncated       回源失败降级空行的标的（上游 bf7766918 同名键：限速/
     *                        网络失败不 500，缺谁如实列出）
     */
    public record Result(Map<String, List<MinuteKlineRow>> data, boolean fullMinuteLocal,
                         boolean incremental, List<String> truncated) {
    }

    /** 单日分时会话（GET /api/kline/minute-range 的 sessions 项）；prevClose M1 未推导恒 null。 */
    public record Session(String date, Double prevClose, List<MinuteKlineRow> rows) {
    }
}
