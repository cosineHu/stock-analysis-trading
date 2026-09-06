package com.cosine.stock.app.pipeline;

import com.cosine.stock.app.adjustment.executor.AdjustmentSyncExe;
import com.cosine.stock.app.kline.executor.DailyKlineSyncExe;
import com.cosine.stock.infrastructure.config.RealtimeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 盘后管道（票15）：日K同步（轮询池标的）→ 复权双源同步 → 数据质量校验。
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
    private final DataQualityCheckExe qualityCheck;
    private final RealtimeProperties properties;

    public PostMarketPipeline(DailyKlineSyncExe dailyKlineSync, AdjustmentSyncExe adjustmentSync,
                              DataQualityCheckExe qualityCheck, RealtimeProperties properties) {
        this.dailyKlineSync = dailyKlineSync;
        this.adjustmentSync = adjustmentSync;
        this.qualityCheck = qualityCheck;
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

        step("adjustment-sync", () -> adjustmentSync.sync(symbols));

        qualityCheck.check();   // 质量校验自身失败同样记 error_summary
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
