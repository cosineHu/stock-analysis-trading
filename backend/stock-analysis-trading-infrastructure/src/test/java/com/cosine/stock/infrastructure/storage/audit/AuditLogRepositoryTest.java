package com.cosine.stock.infrastructure.storage.audit;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJdbcTest
@Import(PersistenceConfig.class)
class AuditLogRepositoryTest extends AbstractPersistenceTest {

    @Autowired
    AuditLogRepository repository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    Flyway flyway;

    @Test
    void migrationAppliedOnceAndRepeatable() {
        List<Integer> versions = jdbcTemplate.queryForList(
                "SELECT version::int FROM flyway_schema_history WHERE success = true ORDER BY installed_rank",
                Integer.class);
        assertThat(versions).contains(1);

        // 重跑迁移应幂等（no-op）
        flyway.migrate();
        List<Integer> after = jdbcTemplate.queryForList(
                "SELECT version::int FROM flyway_schema_history WHERE success = true ORDER BY installed_rank",
                Integer.class);
        assertThat(after).isEqualTo(versions);
    }

    @Test
    void roundTripPersistsAndReadsBackJsonbDetail() throws Exception {
        AuditLog saved = repository.save(
                new AuditLog(42L, "USER_LOGIN", "{\"ip\":\"10.0.0.1\",\"result\":\"ok\"}"));

        assertThat(saved.getId()).isNotNull();

        AuditLog loaded = repository.findById(saved.getId()).orElseThrow();
        assertThat(loaded.getUserId()).isEqualTo(42L);
        assertThat(loaded.getAction()).isEqualTo("USER_LOGIN");
        assertThat(loaded.getCreatedAt()).isNotNull();

        // PG 会规范化 jsonb 输出格式（空格等），按 JSON 树比较语义
        ObjectMapper mapper = new ObjectMapper();
        assertThat(mapper.readTree(loaded.getDetail()))
                .isEqualTo(mapper.readTree("{\"ip\":\"10.0.0.1\",\"result\":\"ok\"}"));
    }

    @Test
    void findByUserIdReturnsNewestFirst() {
        repository.save(new AuditLog(null, 7L, "USER_LOGIN", null, Instant.parse("2026-09-01T09:00:00Z")));
        repository.save(new AuditLog(null, 7L, "SECRET_READ", null, Instant.parse("2026-09-01T09:05:00Z")));
        repository.save(new AuditLog(null, 8L, "USER_LOGIN", null, Instant.parse("2026-09-01T09:03:00Z")));

        List<AuditLog> hits = repository.findByUserIdOrderByCreatedAtDesc(7L);

        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).getAction()).isEqualTo("SECRET_READ");
        assertThat(hits.get(1).getAction()).isEqualTo("USER_LOGIN");
    }

    @Test
    void findByActionAndCreatedAtAfterFiltersBoth() {
        Instant t0 = Instant.parse("2026-09-01T09:00:00Z");
        repository.save(new AuditLog(null, 1L, "USER_LOGIN", null, t0));
        repository.save(new AuditLog(null, 2L, "CONFIG_CHANGE", null, t0));

        List<AuditLog> logins = repository.findByActionAndCreatedAtAfter("USER_LOGIN", t0.minusSeconds(60));

        assertThat(logins).hasSize(1);
        assertThat(logins.get(0).getAction()).isEqualTo("USER_LOGIN");
    }
}
