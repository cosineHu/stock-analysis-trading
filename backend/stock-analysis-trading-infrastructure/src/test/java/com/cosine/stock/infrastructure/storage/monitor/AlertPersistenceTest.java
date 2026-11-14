package com.cosine.stock.infrastructure.storage.monitor;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M3-04 S3：alerts 持久化缝——
 * 完整 AlertEvent jsonb 往返保真（契约键逐键 + ext 键 + null 保留）、
 * list_recent 语义（cutoff/source/type 过滤、ts 倒序、limit 截断）、
 * count 非过滤总数、clear 回清除条数、按 ts 删用户隔离（他人/不存在 → 0）、
 * 保留窗口 pruneBefore 惰性清理语义。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class AlertPersistenceTest extends AbstractPersistenceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    JdbcTemplate jdbc;

    AlertRepository repository;

    @BeforeEach
    void setUp() {
        // 纯 JdbcTemplate store 手工装配（MonitorRuleRepository 测试同款：
        // @DataJdbcTest 切片不扫 @Component/@Repository 注解类）
        repository = new AlertRepository(jdbc);
        jdbc.update("DELETE FROM alerts");
    }

    /** 契约全键 AlertEvent（§2.7；缺源 null 保留 + ext 富化键）。 */
    static Map<String, Object> fullEvent(long ts) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("ts", ts);
        event.put("rule_id", "rule_full_roundtrip");
        event.put("rule_name", "全字段告警");
        event.put("source", "ladder");
        event.put("type", "炸板预警");
        event.put("symbol", "600519.SH");
        event.put("name", "贵州茅台");
        event.put("message", "炸板预警 · 封单 520 手 ≤ 1,000 手");
        event.put("price", 13.31);
        event.put("change_pct", 0.098);
        event.put("signals", new ArrayList<>(List.of("signal_limit_up")));
        event.put("severity", "warn");
        event.put("strategy_id", null);
        event.put("conditions", new ArrayList<>());
        event.put("logic", "and");
        event.put("sector_kind", null);
        event.put("sector_key", null);
        event.put("sector_name", null);
        event.put("sector_source_field", null);
        event.put("sector_value", null);
        event.put("sector_level", null);
        event.put("window_change_pct", null);
        event.put("coverage_ratio", null);
        event.put("valid_count", null);
        event.put("total_count", null);
        event.put("up_count", null);
        event.put("down_count", null);
        event.put("leader", null);
        event.put("abnormal_window", null);
        event.put("abnormal_value", null);
        event.put("abnormal_threshold", null);
        event.put("abnormal_closeness", null);
        // ext 富化键（契约 [key: string]: unknown）
        event.put("sealed_value", 520);
        event.put("sealed_metric", "sealed_vol");
        return event;
    }

    @Test
    void insertThenRoundTripPreservesFullEventShape() throws Exception {
        long ts = 1783612800000L;
        Map<String, Object> event = fullEvent(ts);
        long id = repository.insert(42L, ts, "rule_full_roundtrip", "ladder", "炸板预警",
                JSON.writeValueAsString(event));
        assertThat(id).isPositive();

        AlertRepository.AlertRow row = repository.latestAt(42L, ts).orElseThrow();
        assertThat(row.ts()).isEqualTo(ts);
        assertThat(row.userId()).isEqualTo(42L);
        assertThat(row.ruleId()).isEqualTo("rule_full_roundtrip");
        assertThat(row.source()).isEqualTo("ladder");
        assertThat(row.type()).isEqualTo("炸板预警");

        // jsonb 不保键序 → 解析后逐键比对（契约键全集 + ext 键 + null 保留）
        Map<String, Object> stored = JSON.readValue(row.payloadJson(),
                new TypeReference<Map<String, Object>>() {
                });
        Map<String, Object> expected = fullEvent(ts);
        assertThat(stored.keySet()).containsExactlyInAnyOrderElementsOf(expected.keySet());
        expected.forEach((key, value) -> assertThat(stored.get(key)).as("key " + key).isEqualTo(value));
    }

    @Test
    void listFiltersByCutoffSourceAndTypeOrdersByTsDesc() {
        long base = 1783612800000L;
        insert(42L, base, "rule_a", "ladder", "炸板预警");
        insert(42L, base + 1000, "rule_b", "strategy", "new_entry");
        insert(42L, base + 2000, "rule_c", "strategy", "dropped");
        insert(42L, base + 3000, "rule_d", "ladder", "炸板预警");
        insert(43L, base + 4000, "rule_e", "ladder", "炸板预警");   // 他人记录

        // 时间倒序
        assertThat(repository.list(42L, 0, 100, null, null)
                .stream().map(AlertRepository.AlertRow::ruleId).toList())
                .containsExactly("rule_d", "rule_c", "rule_b", "rule_a");

        // cutoff 过滤（近 N 天窗口的 SQL 面）
        assertThat(repository.list(42L, base + 1500, 100, null, null)
                .stream().map(AlertRepository.AlertRow::ruleId).toList())
                .containsExactly("rule_d", "rule_c");

        // source/type 精确过滤
        assertThat(repository.list(42L, 0, 100, "strategy", null)
                .stream().map(AlertRepository.AlertRow::ruleId).toList())
                .containsExactly("rule_c", "rule_b");
        assertThat(repository.list(42L, 0, 100, null, "炸板预警")
                .stream().map(AlertRepository.AlertRow::ruleId).toList())
                .containsExactly("rule_d", "rule_a");
        assertThat(repository.list(42L, 0, 100, "strategy", "dropped")
                .stream().map(AlertRepository.AlertRow::ruleId).toList())
                .containsExactly("rule_c");

        // limit 截断（取最新）
        assertThat(repository.list(42L, 0, 2, null, null)
                .stream().map(AlertRepository.AlertRow::ruleId).toList())
                .containsExactly("rule_d", "rule_c");

        // count 非过滤总数（TSP alert_store.count 同语义），他人记录不计数
        assertThat(repository.count(42L)).isEqualTo(4);
        assertThat(repository.count(43L)).isEqualTo(1);
        assertThat(repository.count(44L)).isZero();
    }

    @Test
    void clearReturnsDeletedCountAndIsUserScoped() {
        long base = 1783612800000L;
        insert(42L, base, "rule_a", "ladder", "炸板预警");
        insert(42L, base + 1, "rule_b", "ladder", "炸板预警");
        insert(43L, base + 2, "rule_c", "ladder", "炸板预警");

        assertThat(repository.deleteAll(42L)).isEqualTo(2);
        assertThat(repository.count(42L)).isZero();
        assertThat(repository.count(43L)).isEqualTo(1);   // 他人记录不受伤
        assertThat(repository.deleteAll(42L)).isZero();   // 空清零
    }

    @Test
    void deleteByTsIsUserScoped() {
        long ts = 1783612800000L;
        insert(42L, ts, "rule_a", "ladder", "炸板预警");
        insert(43L, ts, "rule_b", "ladder", "炸板预警");   // 同 ts 跨用户

        // 他人同 ts 记录不可见 → 0（隔离谓词）
        assertThat(repository.deleteByTs(43L, ts)).isEqualTo(1);
        assertThat(repository.deleteByTs(42L, ts + 999)).isZero();
        assertThat(repository.deleteByTs(42L, ts)).isEqualTo(1);
        assertThat(repository.count(42L)).isZero();
    }

    @Test
    void pruneBeforeRemovesOnlyExpiredRowsOfSameUser() {
        long base = 1783612800000L;
        insert(42L, base - 100, "rule_old", "ladder", "炸板预警");
        insert(42L, base, "rule_edge", "ladder", "炸板预警");
        insert(42L, base + 100, "rule_new", "ladder", "炸板预警");
        insert(43L, base - 100, "rule_foreign_old", "ladder", "炸板预警");

        // 保留窗口清理：ts < cutoff 删（cutoff 边界行保留——TSP prune `>= cutoff` 同语义）
        assertThat(repository.pruneBefore(42L, base)).isEqualTo(1);
        assertThat(repository.list(42L, 0, 100, null, null)
                .stream().map(AlertRepository.AlertRow::ruleId).toList())
                .containsExactly("rule_new", "rule_edge");
        // 他人超期记录不受伤
        assertThat(repository.count(43L)).isEqualTo(1);
        assertThat(repository.pruneBefore(42L, base)).isZero();
    }

    private void insert(long userId, long ts, String ruleId, String source, String type) {
        repository.insert(userId, ts, ruleId, source, type, "{\"ts\":" + ts + "}");
    }
}
