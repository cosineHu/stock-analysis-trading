package com.cosine.stock.infrastructure.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * 持久化缝基类（spec 三缝体系的 S3 持久化缝，§12.6 测试体系第 2 环）：
 * 真实 PostgreSQL + Redis 容器，供仓储与迁移测试复用。本地与 CI 均需 Docker。
 *
 * <p>单例容器（static 手动 start，非 JUnit @Container 每类生命周期）：
 * @DataJdbcTest 的 Spring 上下文会跨测试类缓存，若容器随测试类停止，
 * 后续类复用缓存上下文的 ConnectionDetails 会连到已死端口（票15 引入
 * 第二个持久化测试类 PipelineJobStoreTest 时暴露）。单例容器整个
 * surefire JVM 存活；RYUK 禁用环境下用 shutdown hook 显式回收。
 */
@Tag("integration")
public abstract class AbstractPersistenceTest {

    @Autowired
    JdbcTemplate jdbcTemplate;

    /**
     * fixture 用户池（V38 外键级联配套，checkpoint 补记·三十三）：用户域表自
     * V38 起对 users 有 ON DELETE CASCADE 外键，持久化测试的合成 user_id
     * （实测 11/12/42）必须引用真实 users 行。每个测试方法前幂等预置 id
     * 1..50；超池 id 用 {@link #seedUser(long)}。
     */
    @BeforeEach
    void seedFixtureUsers() {
        String sql = "INSERT INTO users (id, username, password_hash) VALUES (?, ?, 'fixture') ON CONFLICT DO NOTHING";
        for (long id = 1; id <= 50; id++) {
            jdbcTemplate.update(sql, id, "fixture-" + id);
        }
    }

    /** 超池 fixture id 的按需预置（幂等）。 */
    protected void seedUser(long id) {
        jdbcTemplate.update(
                "INSERT INTO users (id, username, password_hash) VALUES (?, ?, 'fixture') ON CONFLICT DO NOTHING",
                id, "fixture-" + id);
    }

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg18-trixie")
            .withUrlParam("stringtype", "unspecified");

    /**
     * 供后续基础设施测试复用。注意：不能标 @ServiceConnection——
     * @DataJdbcTest 切片无 Redis 自动配置，会抛 ConnectionDetailsNotFoundException；
     * 需要连接注入的全上下文测试（start 模块）自行声明。
     */
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            POSTGRES.stop();
            REDIS.stop();
        }, "persistence-test-containers-stop"));
    }
}
