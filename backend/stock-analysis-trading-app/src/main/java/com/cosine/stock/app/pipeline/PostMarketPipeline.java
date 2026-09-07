package com.cosine.stock.app.pipeline;

import com.cosine.stock.app.adjustment.executor.AdjustmentSyncExe;
import com.cosine.stock.app.kline.executor.DailyKlineSyncExe;
import com.cosine.stock.app.kline.executor.EnrichedUpdateExe;
import com.cosine.stock.app.market.executor.MarketIndicatorsExe;
import com.cosine.stock.app.notify.executor.SystemEventBridge;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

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

    public PostMarketPipeline(DailyKlineSyncExe dailyKlineSync, AdjustmentSyncExe adjustmentSync,
                              EnrichedUpdateExe enrichedUpdate, MarketIndicatorsExe marketIndicators,
                              UserContextResolver userContextResolver, DataQualityCheckExe qualityCheck,
                              SystemEventBridge systemEventBridge,
                              RealtimeProperties properties) {
        this.dailyKlineSync = dailyKlineSync;
        this.adjustmentSync = adjustmentSync;
        this.enrichedUpdate = enrichedUpdate;
        this.marketIndicators = marketIndicators;
        this.userContextResolver = userContextResolver;
        this.qualityCheck = qualityCheck;
        this.systemEventBridge = systemEventBridge;
        this.properties = properties;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public void execute() throws Exception {
        List<String> symbols = properties.getPoll().getSymbols();

        int klineRows = step("kline-sync", () -> dailyKlineSync.sync(symbols, KLINE_BACKFILL_DAYS));
        log.info("post-market kline sync: {} rows for {} symbols", klineRows, symbols.size());

        // 管道上下文：全局键链（env → sys pool），绝不触碰用户凭证（§9.7-C，票18）
        step("adjustment-sync", () -> adjustmentSync.syncForPipeline(symbols));

        // 票 M2-04：enriched 15 列重算落盘——依赖 kline-sync（原始行情）与
        // adjustment-sync（前复权因子），故置于其后；同标的全历史重算按
        // (symbol,date) upsert 幂等（job 幂等键沿用票15，重跑安全）。
        int enrichedRows = step("enriched-update", () -> enrichedUpdate.sync(symbols));
        log.info("post-market enriched update: {} rows for {} symbols", enrichedRows, symbols.size());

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
