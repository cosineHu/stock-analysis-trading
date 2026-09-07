package com.cosine.stock.app.pipeline;

import java.time.LocalDate;

/**
 * 管道完成回调（票 M3-05，方向 app→app）：PipelineJobRunner 在管道任务
 * <b>SUCCEEDED 落账后</b>逐个通知监听者（监控评估引擎挂此钩子触发 date/日频族
 * 盘后评估）。
 *
 * <p>约定：只回调真实执行成功的一轮（skipped 幂等跳过不回调）；回调异常被
 * runner 隔离（WARN 留痕），不影响任务结果。
 */
@FunctionalInterface
public interface PipelineCompletionListener {

    /** 管道任务当日成功执行后回调（jobName 见 MarketPipeline#name）。 */
    void onPipelineSucceeded(String jobName, LocalDate tradeDate);
}
