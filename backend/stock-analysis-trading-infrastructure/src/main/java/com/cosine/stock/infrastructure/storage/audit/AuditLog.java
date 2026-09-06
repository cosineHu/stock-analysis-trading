package com.cosine.stock.infrastructure.storage.audit;

import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.PersistenceCreator;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * 审计日志记录（audit_logs 表）。敏感操作（登录、密钥读写、配置变更、Agent 会话操作）落此表。
 */
@Table("audit_logs")
public class AuditLog {

    @Id
    private Long id;

    private Long userId;

    private String action;

    /** JSONB 列，字符串形态存取 */
    private String detail;

    private Instant createdAt;

    public AuditLog(Long userId, String action, String detail) {
        this.userId = userId;
        this.action = action;
        this.detail = detail;
        this.createdAt = Instant.now();
    }

    @PersistenceCreator
    AuditLog(Long id, Long userId, String action, String detail, Instant createdAt) {
        this.id = id;
        this.userId = userId;
        this.action = action;
        this.detail = detail;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getAction() {
        return action;
    }

    public String getDetail() {
        return detail;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
