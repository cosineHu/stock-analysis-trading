package com.cosine.stock.app.pipeline;

import com.cosine.stock.app.adjustment.executor.AdjustmentSyncExe;
import com.cosine.stock.app.adjustment.executor.EtfAdjFactorSyncExe;
import com.cosine.stock.app.kline.executor.DailyKlineSyncExe;
import com.cosine.stock.app.kline.executor.EnrichedUpdateExe;
import com.cosine.stock.app.kline.executor.EtfDailySyncExe;
import com.cosine.stock.app.kline.executor.EtfEnrichedUpdateExe;
import com.cosine.stock.app.kline.executor.IndexDailySyncExe;
import com.cosine.stock.app.market.executor.MarketIndicatorsExe;
import com.cosine.stock.domain.market.MarketSessions;

import com.cosine.stock.app.notify.executor.SystemEventBridge;
import com.cosine.stock.app.regime.RegimeBuilderExe;
import com.cosine.stock.app.screener.ScreenerHitEvalExe;
import com.cosine.stock.app.setting.executor.PreferenceWriteExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import java.time.LocalDate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 盘后管道（票15；票 M2-04 增 enriched 步骤；票 M2-05 增市场指标步骤）：
 * 日K同步（轮询池标的）→ 复权双源同步 → enriched 15 列重算落盘 → 市场级派生
 * 指标（§10.1 四件）→ 数据质量校验 → 质量告警经 SYSTEM 事件桥送通知路由（票17 AC6）。
 * 复用既有 executor；步骤失败抛出（带步骤名）由 PipelineJobRunner 记入
 * job error_summary，单步失败不继续后续步骤、不崩进程。
 */
@Component
public class PostMarketPipeline implements MarketPipeline {

    public static final String NAME = "post-market";
    /** 日K回看天数：增量窗口（幂等 upsert，重跑安全）。 */
    static final int KLINE_BACKFILL_DAYS = 30;

    private static final Logger log = LoggerFactory.getLogger(PostMarketPipeline.class);

    private final DailyKlineSyncExe dailyKlineSync;
    private final AdjustmentSyncExe adjustmentSync;
    private final EnrichedUpdateExe enrichedUpdate;
    private final MarketIndicatorsExe marketIndicators;
    private final UserContextResolver userContextResolver;
    private final DataQualityCheckExe qualityCheck;
    private final SystemEventBridge systemEventBridge;
    private final RealtimeProperties properties;
    private final ParquetInstrumentsRepository instrumentsRepository;
    private final ParquetInstrumentsRepository etfInstrumentsRepository;
    private final IndexDailySyncExe indexDailySync;
    private final EtfDailySyncExe etfDailySync;
    private final EtfAdjFactorSyncExe etfAdjFactorSync;
    private final EtfEnrichedUpdateExe etfEnrichedUpdate;
    private final RegimeBuilderExe regimeBuilder;
    private final PreferenceWriteExe preferenceWrite;
    private final ScreenerHitEvalExe screenerHitEval;

    public PostMarketPipeline(DailyKlineSyncExe dailyKlineSync, AdjustmentSyncExe adjustmentSync,
                              EnrichedUpdateExe enrichedUpdate, MarketIndicatorsExe marketIndicators,
                              UserContextResolver userContextResolver, DataQualityCheckExe qualityCheck,
                              SystemEventBridge systemEventBridge,
                              RealtimeProperties properties,
            ParquetInstrumentsRepository instrumentsRepository,
            @Qualifier("parquetEtfInstrumentsRepository")
            ParquetInstrumentsRepository etfInstrumentsRepository,
            IndexDailySyncExe indexDailySync, EtfDailySyncExe etfDailySync,
            EtfAdjFactorSyncExe etfAdjFactorSync, EtfEnrichedUpdateExe etfEnrichedUpdate,
            RegimeBuilderExe regimeBuilder, PreferenceWriteExe preferenceWrite,
            ScreenerHitEvalExe screenerHitEval) {
        this.dailyKlineSync = dailyKlineSync;
        this.adjustmentSync = adjustmentSync;
        this.enrichedUpdate = enrichedUpdate;
        this.marketIndicators = marketIndicators;
        this.userContextResolver = userContextResolver;
        this.qualityCheck = qualityCheck;
        this.systemEventBridge = systemEventBridge;
        this.properties = properties;
        this.instrumentsRepository = instrumentsRepository;
        this.etfInstrumentsRepository = etfInstrumentsRepository;
        this.indexDailySync = indexDailySync;
        this.etfDailySync = etfDailySync;
        this.etfAdjFactorSync = etfAdjFactorSync;
        this.etfEnrichedUpdate = etfEnrichedUpdate;
        this.regimeBuilder = regimeBuilder;
        this.preferenceWrite = preferenceWrite;
        this.screenerHitEval = screenerHitEval;
    }

    @Override
    public String name() {
        return NAME;
    }

    /** 盘后标的宇宙：instruments 全表 → 回退轮询集合。 */
    private List<String> universe() {
        var all = instrumentsRepository.all();
        if (!all.isEmpty()) {
            List<String> symbols = new ArrayList<>(all.keySet());
            Collections.sort(symbols);
            log.info("post-market universe: {} symbols from instruments", symbols.size());
            return symbols;
        }
        List<String> fallback = properties.getPoll().getSymbols();
        log.warn("instruments 目录为空，回退轮询集合（{} 只）——看板广度将不完整", fallback.size());
        return fallback;
    }

    @Override
    public void execute() throws Exception {
        // 标的宇宙 = 全市场 instruments 目录（上游 universe 语义；轮询小集合只服务
        // 实时监控，盘后管道增量应覆盖全市场，否则 enriched 分区残缺、看板广度失真）。
        // 目录面缺失（冷启动）时回退轮询集合，保持「没数据也能跑」。
        List<String> symbols = universe();

        int klineRows = step("kline-sync", () -> dailyKlineSync.sync(symbols, KLINE_BACKFILL_DAYS));
        log.info("post-market kline sync: {} rows for {} symbols", klineRows, symbols.size());

        // 管道上下文：全局键链（env → sys pool），绝不触碰用户凭证（§9.7-C，票18）
        step("adjustment-sync", () -> adjustmentSync.syncForPipeline(symbols));

        // 票 M2-04：enriched 15 列重算落盘——依赖 kline-sync（原始行情）与
        // adjustment-sync（前复权因子），故置于其后；同标的全历史重算按
        // (symbol,date) upsert 幂等（job 幂等键沿用票15，重跑安全）。
        int enrichedRows = step("enriched-update", () -> enrichedUpdate.sync(symbols));
        log.info("post-market enriched update: {} rows for {} symbols", enrichedRows, symbols.size());

        // 指数日K同步（checkpoint §三十三）：kline_index_daily 增量（instruments_index
        // 全量，空表回退核心四只固定清单）；无 kline.daily.batch 能力档 → 步内跳过
        // 不抛（上游 _log_cap_unavailable 同语义）。
        int indexRows = step("index-daily-sync", () -> indexDailySync.syncDaily(KLINE_BACKFILL_DAYS));
        log.info("post-market index daily sync: {} rows", indexRows);

        // ETF 日K同步（checkpoint §三十四）：kline_etf_daily 增量。
        int etfRows = step("etf-daily-sync", () -> etfDailySync.syncDaily(KLINE_BACKFILL_DAYS));
        log.info("post-market etf daily sync: {} rows", etfRows);

        // ETF 复权因子（checkpoint §三十五）：tickflow ex_factors 单源 →
        // adj_factor_etf（能力未登记 → 步内跳过 0；分块失败保旧因子）。
        step("etf-adjfactor-sync", () -> etfAdjFactorSync.sync());

        // ETF enriched（checkpoint §三十五）：全历史前复权重算 → kline_etf_enriched
        // （上游 compute_enriched(instruments=None) 同语义：无连板/ST 面）。目录
        // 空 → 0 行不造数；置于 etf-daily-sync / etf-adjfactor-sync 之后（依赖两者）。
        List<String> etfSymbols = new ArrayList<>(etfInstrumentsRepository.all().keySet());
        Collections.sort(etfSymbols);
        int etfEnrichedRows = step("etf-enriched-update", () -> etfEnrichedUpdate.sync(etfSymbols));
        log.info("post-market etf enriched update: {} rows for {} symbols",
                etfEnrichedRows, etfSymbols.size());

        // M16-P3 选股命中回灌结算：先 seed 命中清单（screener_runs 快照展开），
        // 再把 pending 推进到 done/no_base。置于 kline 全链之后（前向收益需要最新
        // enriched 分区）。红线：只统计不校准——本步不写任何权重/评分。
        int seeded = step("screener-hit-seed", () -> screenerHitEval.seed(null, null));
        int settledHits = step("screener-hit-settle", () -> screenerHitEval.settle(null, null));
        log.info("post-market screener hit eval: {} seeded, {} settled", seeded, settledHits);

        // 票 M2-05：市场级派生指标（§10.1 四件）——依赖当日 enriched 分区，置于其后；
        // 计算域 = enriched 分区内全部标的。温度权重经配置链随执行用户即时解析
        // （调度面 = 借用的首个 ACTIVE ADMIN，rerun = 调用管理员）；无 enriched 分区
        // （如非交易日重跑）→ 跳过不落盘。质量观测联动留待 screener 市场快照票复用。
        Optional<ParquetMarketIndicatorsRepository.DatedIndicators> snapshot =
                step("market-indicators",
                        () -> marketIndicators.computeLatest(userContextResolver.currentUserId()));
        snapshot.ifPresent(s -> log.info(
                "post-market market indicators for {}: temperature {}, active index {}",
                s.date(), s.indicators().temperature().score(), s.indicators().activeMarketIndex()));

        // M11-P0.5：regime 增量补算（上游 pipeline_regime_enabled 开关语义，默认关）。
        // 依赖当日 enriched 分区（regime 聚合只读 enriched），置于其后；窗口 =
        // regime_batch_days 偏好（默认 3，日历日近似交易日窗口——幂等重算安全），
        // 阶段标签由 relabelPhases 对合并后全序列重推，增量与全量一致。分区缺
        // （非交易日）→ recompute 区间无行、合并零替换，天然跳过。开关/窗口按
        // 借用用户偏好解析（调度面 = 借用的首个 ACTIVE ADMIN，同 market-indicators
        // 温度权重口径）；regime_history 不可写会抛 → 记 error_summary（与其他
        // 步骤同语义，调度器次日重试幂等）。
        long regimeUid = userContextResolver.currentUserId();
        boolean regimeEnabled = preferenceWrite.read(regimeUid, "pipeline_regime_enabled")
                .filter(Boolean.class::isInstance)
                .map(Boolean.class::cast)
                .orElse(false);   // 未设置 = 上游默认关——不改变既有管道行为
        if (regimeEnabled) {
            int regimeBatchDays = preferenceWrite.read(regimeUid, "regime_batch_days")
                    .filter(Number.class::isInstance)
                    .map(n -> ((Number) n).intValue())
                    .orElse(3);
            var regimeResult = step("regime-recompute", () -> regimeBuilder.recompute(
                    // M60（M52 同款口径）：批量窗口起点北京时间今日
                    MarketSessions.cnToday().minusDays(Math.max(regimeBatchDays, 1) - 1L), null));
            log.info("post-market regime recompute: computed {} phase days {}",
                    regimeResult.get("computed"), regimeResult.get("phase_days"));
        } else {
            log.info("post-market regime recompute skipped (pipeline_regime_enabled=false)");
        }

        qualityCheck.check();   // 质量校验自身失败同样记 error_summary

        // 票17 AC6：质量告警（QUALITY_ALERT）→ SYSTEM 事件桥 → 通知路由真实送达。
        // 桥自身吞异常（flushNewAlerts 不抛出），不影响管道成功状态。
        int dispatched = systemEventBridge.flushNewAlerts();
        if (dispatched > 0) {
            log.info("post-market quality alerts dispatched via notify routes: {}", dispatched);
        }
    }

    /** 步骤包装：异常附步骤名后重抛（错误摘要可定位失败环节）。 */
    private <T> T step(String stepName, Step<T> step) throws Exception {
        try {
            return step.run();
        } catch (Exception e) {
            throw new IllegalStateException("step " + stepName + " failed: " + e.getMessage(), e);
        }
    }

    @FunctionalInterface
    private interface Step<T> {
        T run() throws Exception;
    }
}
