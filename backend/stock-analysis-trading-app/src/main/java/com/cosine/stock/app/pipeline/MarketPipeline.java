package com.cosine.stock.app.pipeline;

/**
 * 盘前/盘后管道步骤契约（票15）。实现为一个命名任务：
 * 步骤异常向上抛出由 PipelineJobRunner 捕获记入 job error_summary（FAILED 不崩进程）。
 */
public interface MarketPipeline {

    /** job 名（幂等键成分之一）：pre-market / post-market。 */
    String name();

    /** 执行步骤；失败抛异常（message 进 error_summary）。 */
    void execute() throws Exception;
}
