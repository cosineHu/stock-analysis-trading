package com.cosine.stock.infrastructure.storage;

import org.junit.jupiter.api.Tag;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 持久化缝基类（spec 三缝体系的 S3 持久化缝，§12.6 测试体系第 2 环）：
 * 真实 PostgreSQL + Redis 容器，供仓储与迁移测试复用。本地与 CI 均需 Docker。
 */
@Testcontainers
@Tag("integration")
public abstract class AbstractPersistenceTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    /**
     * 供后续基础设施测试复用。注意：不能标 @ServiceConnection——
     * @DataJdbcTest 切片无 Redis 自动配置，会抛 ConnectionDetailsNotFoundException；
     * 需要连接注入的全上下文测试（start 模块）自行声明。
     */
    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
}
