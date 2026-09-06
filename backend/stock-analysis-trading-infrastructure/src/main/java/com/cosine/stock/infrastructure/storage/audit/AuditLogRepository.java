package com.cosine.stock.infrastructure.storage.audit;

import org.springframework.data.repository.CrudRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AuditLogRepository extends CrudRepository<AuditLog, Long> {

    List<AuditLog> findByUserIdOrderByCreatedAtDesc(Long userId);

    List<AuditLog> findByActionAndCreatedAtAfter(String action, Instant since);

    /** 游标式拉取（票17 SystemEventBridge）：id 大于游标、按 id 升序（audit_logs 增长后应改 action 过滤）。 */
    List<AuditLog> findByIdGreaterThanOrderByIdAsc(Long cursor);

    /** 按动作过滤的游标式拉取（audit_logs 增长后避免全表拉取）。 */
    List<AuditLog> findByActionAndIdGreaterThanOrderByIdAsc(String action, Long cursor);

    /** 当前最大 id（游标初始化：进程启动前的历史告警不回放）。 */
    Optional<AuditLog> findTopByOrderByIdDesc();
}
