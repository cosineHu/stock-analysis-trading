package com.cosine.stock.infrastructure.storage.mining;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * mining run 启动恢复（票 M4.5-02；PipelineScheduler 启动恢复同款惯例——
 * <b>@PostConstruct</b> 在 context refresh 内、Servlet 容器开始接受连接之前完成，
 * 无「Web 流量早到建 run 被误杀」窗口）。进程重启后内存 MiningRunRegistry 必空：
 * <b>无进程句柄即无活任务</b>，PG 索引表中 queued/running/cancelling 任何非终态
 * 行都属上次进程悬挂 → 一律标 interrupted（六终态之一，「重启状态机不悬挂」，
 * spec 用户故事 20 / 决议「中断恢复」）。无条件出清路径：不做存活判定（活跃进程
 * 的 run 不会跨启动存活）。DB 不可用 → 启动失败 fail-closed（与 PipelineScheduler
 * 先例一致；要求「索引故障不阻断启动」需另立决议）。
 */
@Component
public class MiningRunIndexStartupRecovery {

    private static final Logger log = LoggerFactory.getLogger(MiningRunIndexStartupRecovery.class);

    private final MiningRunIndexRepository repository;

    public MiningRunIndexStartupRecovery(MiningRunIndexRepository repository) {
        this.repository = repository;
    }

    /** 启动即出清（迁移行数仅观测告警）。 */
    @PostConstruct
    public void recoverOnStartup() {
        int recovered = repository.markAllInterrupted();
        if (recovered > 0) {
            log.warn("mining run restart recovery: marked {} active run(s) interrupted", recovered);
        }
    }
}
