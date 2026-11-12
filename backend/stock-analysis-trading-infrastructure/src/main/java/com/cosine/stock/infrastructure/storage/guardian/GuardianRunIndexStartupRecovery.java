package com.cosine.stock.infrastructure.storage.guardian;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * guardian run 启动恢复（MiningRunIndexStartupRecovery 同款惯例——@PostConstruct
 * 在 context refresh 内、Servlet 容器接受连接之前完成，无「Web 流量早到建 run
 * 被误杀」窗口）。进程重启后内存 GuardianRunRegistry 必空：<b>无进程句柄即无
 * 活任务</b>，PG 索引表任何未终态行都属上次进程悬挂 → 一律标 interrupted。
 * DB 不可用 → 启动失败 fail-closed（先例一致）。
 */
@Component
public class GuardianRunIndexStartupRecovery {

    private static final Logger log = LoggerFactory.getLogger(GuardianRunIndexStartupRecovery.class);

    private final GuardianRunIndexRepository repository;

    public GuardianRunIndexStartupRecovery(GuardianRunIndexRepository repository) {
        this.repository = repository;
    }

    @PostConstruct
    public void recoverOnStartup() {
        int recovered = repository.markAllInterrupted();
        if (recovered > 0) {
            log.warn("guardian run restart recovery: marked {} active run(s) interrupted", recovered);
        }
    }
}
