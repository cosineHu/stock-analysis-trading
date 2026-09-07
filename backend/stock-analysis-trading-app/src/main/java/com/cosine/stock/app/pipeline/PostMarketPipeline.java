package com.cosine.stock.app.pipeline;

import com.cosine.stock.app.adjustment.executor.AdjustmentSyncExe;
import com.cosine.stock.app.kline.executor.DailyKlineSyncExe;
import com.cosine.stock.app.kline.executor.EnrichedUpdateExe;
import com.cosine.stock.app.notify.executor.SystemEventBridge;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 盘后管道（票15；票 M2-04 增 enriched 步骤）：日K同步（轮询池标的）→
 * 复权双源同步 → enriched 15 列重算落盘 → 数据质量校验 → 质量告警经 SYSTEM
 * 事件桥送通知路由（票17 AC6）。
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
    private final DataQualityCheckExe qualityCheck;
    private final SystemEventBridge systemEventBridge;
    private final RealtimeProperties properties;

    public PostMarketPipeline(DailyKlineSyncExe dailyKlineSync, AdjustmentSyncExe adjustmentSync,
                              EnrichedUpdateExe enrichedUpdate, DataQualityCheckExe qualityCheck,
                              SystemEventBridge systemEventBridge,
                              RealtimeProperties properties) {
        this.dailyKlineSync = dailyKlineSync;
        this.adjustmentSync = adjustmentSync;
        this.enrichedUpdate = enrichedUpdate;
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
