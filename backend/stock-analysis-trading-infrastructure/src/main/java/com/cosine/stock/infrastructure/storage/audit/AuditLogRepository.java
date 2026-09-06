package com.cosine.stock.infrastructure.storage.audit;

import org.springframework.data.repository.CrudRepository;

import java.time.Instant;
import java.util.List;

public interface AuditLogRepository extends CrudRepository<AuditLog, Long> {

    List<AuditLog> findByUserIdOrderByCreatedAtDesc(Long userId);

    List<AuditLog> findByActionAndCreatedAtAfter(String action, Instant since);
}
