package com.cosine.stock.app.adjustment.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.data.executor.GlobalKeyResolution;
import com.cosine.stock.app.data.executor.SystemDataSourceKeys;
import com.cosine.stock.app.setting.executor.SettingResolveQryExe;
import com.cosine.stock.app.setting.executor.UserSecretProvider;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.market.InstrumentTable;
import com.cosine.stock.domain.market.MarketSessions;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.Thscode;
import com.cosine.stock.domain.market.adjustment.AdjustmentDiscrepancy;
import com.cosine.stock.domain.market.adjustment.AdjustmentEvent;
import com.cosine.stock.domain.market.adjustment.AdjustmentFactor;
import com.cosine.stock.domain.market.adjustment.AdjustmentMerger;
import com.cosine.stock.domain.market.adjustment.ForwardAdjustmentCalculator;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoAdjustmentNormalizer;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoClient;
import com.cosine.stock.infrastructure.provider.fuyao.FuyaoException;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowAdjFactorNormalizer;
import com.cosine.stock.infrastructure.provider.tickflow.TickFlowClient;
import com.cosine.stock.infrastructure.storage.audit.AuditLog;
import com.cosine.stock.infrastructure.storage.audit.AuditLogRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetAdjFactorRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 复权双源同步（票14）：fuyao 事件流（主基准，含配股交易所公式）+
 * TickFlow 因子（校验源）→ 事件并集合并 → 因子落盘 + 差异告警。
 *
 * <p>流程：逐标的拉 fuyao corporate-actions → 用本地日K的除权前收盘推导
 * 单事件因子（§12.11 公式）→ 批量拉 TickFlow ex_factors →
 * {@link AdjustmentMerger} 并集/校验 → TSP 兼容 adj_factor/all.parquet 落盘
 * （同键 fuyao 因子胜，TickFlow-only 事件用其原始因子）→
 * 超阈值差异写 audit_logs（ADJ_DISCREPANCY，告警事件）+ 进程内可查记录
 * （阈值内差异仅进程内记录，静默但可查）。
 *
 * <p>阈值 market.adj-merge.threshold-bps（基点，默认 10 = 0.1%）每次运行
 * 经 {@link SettingResolveQryExe} 即时解析——无缓存，改动下一次同步即生效（AC4）。
 */
@Component
public class AdjustmentSyncExe {

    static final String THRESHOLD_CONFIG_KEY = "market.adj-merge.threshold-bps";
    static final String FUYAO_PROVIDER = "fuyao";
    static final String TICKFLOW_PROVIDER = "tickflow";
    static final String FUYAO_ENV_KEY = "FUYAO_API_KEY";
    /** 因子推导的除权前收盘回看窗口（交易日不足时事件因子记 null，不造数）。 */
    static final int PREV_CLOSE_BACKDAYS = 60;

    private static final Logger log = LoggerFactory.getLogger(AdjustmentSyncExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final FuyaoClient fuyaoClient;
    private final TickFlowClient tickFlowClient;
    private final ParquetKlineRepository klineRepository;
    private final ParquetAdjFactorRepository adjFactorRepository;
    private final SettingResolveQryExe settings;
    private final UserSecretProvider userSecrets;
    private final UserContextResolver userContext;
    private final AuditLogRepository auditLogs;
    private final AdjustmentDiscrepancyStore discrepancyStore;
    private final SystemDataSourceKeys systemKeys;

    public AdjustmentSyncExe(FuyaoClient fuyaoClient, TickFlowClient tickFlowClient,
                             ParquetKlineRepository klineRepository,
                             ParquetAdjFactorRepository adjFactorRepository,
                             SettingResolveQryExe settings, UserSecretProvider userSecrets,
                             UserContextResolver userContext, AuditLogRepository auditLogs,
                             AdjustmentDiscrepancyStore discrepancyStore,
                             SystemDataSourceKeys systemKeys) {
        this.fuyaoClient = fuyaoClient;
        this.tickFlowClient = tickFlowClient;
        this.klineRepository = klineRepository;
        this.adjFactorRepository = adjFactorRepository;
        this.settings = settings;
        this.userSecrets = userSecrets;
        this.userContext = userContext;
        this.auditLogs = auditLogs;
        this.discrepancyStore = discrepancyStore;
        this.systemKeys = systemKeys;
    }

    /** 同步结果摘要（sync 端点响应）。 */
    public record SyncResult(int symbols, int mergedEvents, int factorsStored,
                             int exceededCount, int withinCount, int thresholdBps) {
    }

    /**
     * 管道上下文同步（PostMarketPipeline 调用）：§9.7-C 全局键链 env → sys_data_source_pool，
     * 绝不触碰用户凭证；审计/配置按 SYSTEM（user_id=0）解析。
     */
    public SyncResult syncForPipeline(List<String> symbols) {
        return doSync(symbols, 0L, false);
    }

    /** 管理员交互同步：用户凭证优先（按需取数），回退全局键链。 */
    public SyncResult sync(List<String> symbols) {
        return doSync(symbols, userContext.currentUserId(), true);
    }

    private SyncResult doSync(List<String> symbols, long userId, boolean preferUserKeys) {
        if (symbols == null || symbols.isEmpty()) {
            throw new BizException("ADJ-001", "symbols 不能为空");
        }
        List<String> thscodes = InstrumentTable.of(symbols).thscodes().stream().toList();
        int thresholdBps = resolveThresholdBps(userId);

        // 拉双源 + 归一（fuyao 主基准；TickFlow 校验源——档位无该能力时降级单源，
        // 契约：none 档无 adj_factor 限流规则属部署常态而非故障）
        List<AdjustmentEvent> fuyaoEvents = fetchFuyaoEvents(userId, thscodes, preferUserKeys);
        List<AdjustmentEvent> tickflowEvents;
        try {
            tickflowEvents = new TickFlowAdjFactorNormalizer()
                    .normalize(tickFlowClient.adjFactorsBatch(resolveTickFlowKey(userId, preferUserKeys), thscodes, null, null));
        } catch (RuntimeException e) {
            log.warn("TickFlow 复权因子不可用（档位/网络），降级 fuyao 单源: {}", e.getMessage());
            tickflowEvents = List.of();
        }

        // fuyao 主基准因子推导：本地日K回看除权前收盘（缺价事件因子留 null）
        List<AdjustmentEvent> fuyaoWithFactors = deriveFuyaoFactors(fuyaoEvents);

        AdjustmentMerger.MergeResult merged = AdjustmentMerger.merge(fuyaoWithFactors, tickflowEvents, thresholdBps);

        // 落盘：同键 fuyao 因子（主基准）胜；TickFlow-only 事件用其原始因子
        List<AdjustmentFactor> toStore = merged.mergedEvents().stream()
                .filter(e -> e.exFactor() != null)
                .map(e -> new AdjustmentFactor(e.symbol(), e.exDate(), e.exFactor()))
                .toList();
        int stored = toStore.isEmpty() ? 0 : adjFactorRepository.upsert(toStore);

        // 差异：全部进程内可查；超阈值另落 audit 告警（M3 通知路由消费）
        Instant batchAt = Instant.now();
        List<AdjustmentDiscrepancy> all = new ArrayList<>(
                merged.exceeded().size() + merged.withinThreshold().size());
        all.addAll(merged.exceeded());
        all.addAll(merged.withinThreshold());
        discrepancyStore.record(batchAt, all);
        for (AdjustmentDiscrepancy d : merged.exceeded()) {
            auditLogs.save(new AuditLog(userId, "ADJ_DISCREPANCY", auditDetail(batchAt, d)));
            log.warn("复权因子双源差异超阈值: {} {} fuyao={} tickflow={} diff={}bps>{}bps",
                    d.symbol(), d.exDate(), d.fuyaoFactor(), d.tickflowFactor(),
                    String.format("%.2f", d.diffBps()), thresholdBps);
        }
        log.info("adjustment sync done: symbols={}, merged={}, factorsStored={}, exceeded={}, within={}",
                thscodes.size(), merged.mergedEvents().size(), stored,
                merged.exceeded().size(), merged.withinThreshold().size());

        return new SyncResult(thscodes.size(), merged.mergedEvents().size(), stored,
                merged.exceeded().size(), merged.withinThreshold().size(), thresholdBps);
    }

    /** 即时解析阈值（AC4：每次运行重查配置链，无缓存）。 */
    int resolveThresholdBps(long userId) {
        String raw = settings.resolve(userId, THRESHOLD_CONFIG_KEY).value();
        try {
            int bps = Integer.parseInt(raw.trim());
            if (bps < 0) {
                throw new IllegalArgumentException("negative");
            }
            return bps;
        } catch (RuntimeException e) {
            throw new BizException("ADJ-002", "复权差异阈值配置不合法: " + raw);
        }
    }

    private List<AdjustmentEvent> fetchFuyaoEvents(long userId, List<String> thscodes, boolean preferUserKeys) {
        // env 直读优先（FUYAO_API_KEY，与 DailyKlineSyncExe 同链）→ 用户密钥 → 系统池
        String poolKey = systemKeys.plainValue(FUYAO_PROVIDER).orElse(null);
        String userKey = preferUserKeys
                ? userSecrets.plainValue(userId, FUYAO_PROVIDER).orElse(poolKey)
                : poolKey;
        String apiKey = GlobalKeyResolution.envThenPool(
                System.getenv(FUYAO_ENV_KEY), () -> Optional.ofNullable(userKey));
        if (apiKey == null || apiKey.isBlank()) {
            throw new BizException("ADJ-003", "未配置 fuyao API Key（user_secrets/FUYAO_API_KEY/系统密钥池）");
        }
        FuyaoAdjustmentNormalizer normalizer = new FuyaoAdjustmentNormalizer();
        List<AdjustmentEvent> events = new ArrayList<>();
        int skipped = 0;
        for (String thscode : thscodes) {
            try {
                fuyaoClient.adjustmentFactors(apiKey, thscode, null, null)
                        .ifPresent(data -> events.addAll(normalizer.normalize(data)));
            } catch (FuyaoException e) {
                // 上游 caller error（典型 code=1002 Unknown thscode——本地目录含已退市/
                // 改名/待摘牌标的，上游已无该代码）是**逐符号数据问题**而非服务故障：
                // 跳过该符号并留痕，不打断整批。此前单符号报错即整批失败（601198.SH
                // 连续两日拖垮盘后管道，补记·五十六）——复权因子是全市场逐标的拉取，
                // 任一脏代码都不该阻断其余数千标的的同步。
                if (!e.isCallerError()) {
                    throw e;   // 重试耗尽 / 凭证等非数据类错误仍上抛（fail-fast）
                }
                skipped++;
                log.warn("复权因子跳过不可用标的 {}: {}", thscode, e.getMessage());
            }
        }
        if (skipped > 0) {
            log.info("复权因子同步完成：成功 {} 只，跳过 {} 只（上游无该代码）",
                    thscodes.size() - skipped, skipped);
        }
        return events;
    }

    private String resolveTickFlowKey(long userId, boolean preferUserKeys) {
        if (preferUserKeys) {
            String userKey = userSecrets.plainValue(userId, TICKFLOW_PROVIDER).orElse(null);
            if (userKey != null && !userKey.isBlank()) {
                return userKey;
            }
        }
        return systemKeys.plainValue(TICKFLOW_PROVIDER).orElseGet(() -> System.getenv("TICKFLOW_API_KEY"));
    }

    /** fuyao 事件 → 带因子事件（前收盘回看本地日K；缺价事件因子 null 保留）。 */
    private List<AdjustmentEvent> deriveFuyaoFactors(List<AdjustmentEvent> events) {
        // 同标的一次取齐除权前收盘（本地日K，未复权口径）
        Map<String, Map<LocalDate, Double>> closesBySymbol = new LinkedHashMap<>();
        for (AdjustmentEvent e : events) {
            closesBySymbol.computeIfAbsent(e.symbol(), s -> new LinkedHashMap<>());
        }
        for (String symbol : closesBySymbol.keySet()) {
            LocalDate earliest = events.stream()
                    .filter(e -> e.symbol().equals(symbol))
                    // M60：死分支防御兜底同样统一北京时间口径（键源自 events，实际不触发）
                    .map(AdjustmentEvent::exDate).min(LocalDate::compareTo)
                    .orElse(MarketSessions.cnToday());
            for (KlineRow row : klineRepository.readDaily(
                    symbol, earliest.minusDays(PREV_CLOSE_BACKDAYS), earliest.plusYears(1))) {
                closesBySymbol.get(symbol).put(row.date(), row.close());
            }
        }
        List<AdjustmentEvent> out = new ArrayList<>(events.size());
        for (AdjustmentEvent e : events) {
            Double prevClose = prevClose(closesBySymbol.get(e.symbol()), e.exDate());
            Double factor = prevClose == null ? null
                    : ForwardAdjustmentCalculator.eventFactor(prevClose, e);
            if (prevClose != null && factor == null) {
                log.warn("复权因子推导失败（成分非法）: {} {} prevClose={}", e.symbol(), e.exDate(), prevClose);
            }
            out.add(e.withSource(e.source(), factor));
        }
        return out;
    }

    /** 严格早于 exDate 的最近一个收盘价。 */
    private static Double prevClose(Map<LocalDate, Double> closes, LocalDate exDate) {
        Double best = null;
        for (Map.Entry<LocalDate, Double> e : closes.entrySet()) {
            if (e.getKey().isBefore(exDate)) {
                best = e.getValue();   // 升序遍历，最后命中的即最近
            }
        }
        return best;
    }

    private static String auditDetail(Instant batchAt, AdjustmentDiscrepancy d) {
        try {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("batch_at", batchAt.toString());
            detail.put("symbol", d.symbol());
            detail.put("ex_date", d.exDate().toString());
            detail.put("fuyao_factor", d.fuyaoFactor());
            detail.put("tickflow_factor", d.tickflowFactor());
            detail.put("diff_bps", Math.round(d.diffBps() * 100.0) / 100.0);
            return JSON.writeValueAsString(detail);
        } catch (Exception e) {
            return "{\"symbol\":\"" + d.symbol() + "\",\"ex_date\":\"" + d.exDate() + "\"}";
        }
    }
}
