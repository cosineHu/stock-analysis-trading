package com.cosine.stock.adapter.web.workbench;

import com.alibaba.cola.dto.SingleResponse;
import com.cosine.stock.app.pipeline.PipelineJobRunner;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.infrastructure.storage.pipeline.PipelineJobStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管道管理端点（票15）。
 * POST /api/data/pipeline/{name}/rerun  admin 手动重跑（name = pre-market|post-market）；
 *   forced=true（默认）无条件重置当日 job 重跑；forced=false 走调度幂等路径
 *   （当日已 SUCCEEDED 则跳过——与调度器同一入口，可用于验证幂等键）。
 * GET  /api/data/pipeline/jobs?limit=20  job 运行历史（任务名/交易日/状态/耗时/错误摘要）。
 * rerun 的 ADMIN 角色限制在 WebSecurityConfig；jobs 仅认证可读。
 */
@RestController
@RequestMapping("/api/data/pipeline")
public class PipelineController {

    private final PipelineJobRunner runner;
    private final PipelineJobStore jobStore;
    private final UserContextResolver userContextResolver;

    public PipelineController(PipelineJobRunner runner, PipelineJobStore jobStore,
                              UserContextResolver userContextResolver) {
        this.runner = runner;
        this.jobStore = jobStore;
        this.userContextResolver = userContextResolver;
    }

    /** rerun 以调用管理员身份执行（权重/设置链按调用者解析；调度面走借用）。 */
    @PostMapping("/{name}/rerun")
    public SingleResponse<PipelineJobRunner.RunResult> rerun(
            @PathVariable String name,
            @RequestParam(defaultValue = "true") boolean forced) {
        return SingleResponse.of(runner.run(name, forced,
                userContextResolver.currentUserIdOrNull()));
    }

    @GetMapping("/jobs")
    public SingleResponse<List<PipelineJobStore.PipelineJob>> jobs(
            @RequestParam(defaultValue = "20") int limit) {
        return SingleResponse.of(jobStore.recent(limit));
    }
}
