package com.cosine.stock.infrastructure.storage.monitor;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M3-03 S3：monitor_rules 持久化缝——
 * jsonb 完整保真往返（契约全字段逐键断言，jsonb 不保序故按键比对）、
 * upsert 覆盖（rule/enabled/updated_at 更新、created_at 建后不变）、
 * 主键 (user_id, id) 跨用户同 id 隔离、用户隔离谓词、created_at 倒序列表序
 * （同秒 id DESC 兜底）。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class MonitorRulePersistenceTest extends AbstractPersistenceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    JdbcTemplate jdbc;

    MonitorRuleRepository repository;

    @BeforeEach
    void setUp() {
        // 纯 JdbcTemplate store 手工装配（WatchlistRepository 测试同款：@DataJdbcTest
        // 切片不扫 @Component/@Repository 注解类）
        repository = new MonitorRuleRepository(jdbc);
    }

    /** 契约全字段规则（§2.7 MonitorRule；数值取 jsonb 往返稳定形态：整数与平凡小数）。 */
    static Map<String, Object> fullRule() {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("id", "rule_full_roundtrip");
        rule.put("name", "全字段往返");
        rule.put("enabled", true);
        rule.put("type", "signal");
        rule.put("asset_type", "etf");
        rule.put("scope", "symbols");
        rule.put("symbols", new java.util.ArrayList<>(java.util.List.of("600519.SH", "000001.SZ")));
        rule.put("group_id", null);
        rule.put("sector", null);
        rule.put("sector_kind", null);
        rule.put("sector_targets", new java.util.ArrayList<>());
        rule.put("sector_trigger", "change_pct");
        rule.put("threshold_pct", 2.5);
        rule.put("window_minutes", 5);
        rule.put("strategy_id", null);
        rule.put("direction", "both");
        java.util.ArrayList<Object> conditions = new java.util.ArrayList<>();
        Map<String, Object> c1 = new LinkedHashMap<>();
        c1.put("field", "change_pct");
        c1.put("op", "<");
        c1.put("value", 0.05);
        conditions.add(c1);
        Map<String, Object> c2 = new LinkedHashMap<>();
        c2.put("field", "rsi_14");
        c2.put("op", ">=");
        c2.put("value", 30);
        conditions.add(c2);
        rule.put("conditions", conditions);
        rule.put("logic", "or");
        rule.put("cooldown_seconds", 1800);
        rule.put("message", "全字段保真消息");
        rule.put("webhook_url", "https://example.com/hook");
        rule.put("webhook_enabled", true);
        rule.put("webhook_channels", new java.util.ArrayList<>(java.util.List.of("feishu", "email")));
        rule.put("metric", "sealed_vol");
        rule.put("threshold", 5000000);
        rule.put("threshold_volume", 8000);
        rule.put("threshold_amount", 500000);
        Map<String, Object> basicFilter = new LinkedHashMap<>();
        basicFilter.put("price_min", 3);
        basicFilter.put("price_max", 300);
        basicFilter.put("market_cap_min", 100000000);
        basicFilter.put("amount_min", 20000000);
        basicFilter.put("exclude_st", true);
        rule.put("basic_filter", basicFilter);
        rule.put("remind_date", "2026-10-01");
        rule.put("lead_days", 2);
        rule.put("lot_id", "lot_42");
        rule.put("abnormal_window", "10d");
        return rule;
    }

    @Test
    void upsertThenRoundTripPreservesFullRuleShape() throws Exception {
        String json = JSON.writeValueAsString(fullRule());
        repository.upsert(42L, "rule_full_roundtrip", json, true);

        MonitorRuleRepository.MonitorRuleRow row =
                repository.rule(42L, "rule_full_roundtrip").orElseThrow();
        assertThat(row.id()).isEqualTo("rule_full_roundtrip");
        assertThat(row.userId()).isEqualTo(42L);
        assertThat(row.enabled()).isTrue();
        assertThat(row.createdAt()).isNotNull();
        assertThat(row.updatedAt()).isNotNull();

        // jsonb 不保键序 → 解析后逐键比对（全字段保真）
        Map<String, Object> stored = JSON.readValue(row.ruleJson(),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                });
        Map<String, Object> expected = fullRule();
        assertThat(stored.keySet()).containsExactlyInAnyOrderElementsOf(expected.keySet());
        expected.forEach((key, value) -> assertThat(stored.get(key)).as("key " + key).isEqualTo(value));
    }

    @Test
    void upsertOverwritesRuleKeepsCreatedAt() throws Exception {
        repository.upsert(42L, "rule_upsert", JSON.writeValueAsString(fullRule()), true);
        Instant createdAt = repository.rule(42L, "rule_upsert").orElseThrow().createdAt();

        Map<String, Object> edited = fullRule();
        edited.put("id", "rule_upsert");
        edited.put("name", "改名后");
        edited.put("enabled", false);
        edited.put("cooldown_seconds", 60);
        repository.upsert(42L, "rule_upsert", JSON.writeValueAsString(edited), false);

        MonitorRuleRepository.MonitorRuleRow after = repository.rule(42L, "rule_upsert").orElseThrow();
        assertThat(after.enabled()).isFalse();
        assertThat(after.createdAt()).isEqualTo(createdAt);   // 建行时间保留（TSP 编辑同语义）
        // @DataJdbcTest 单事务内 now() = 事务起始时间 → INSERT/UPDATE 同值（生产两事务递增）
        assertThat(after.updatedAt()).isAfterOrEqualTo(createdAt);
        Map<String, Object> stored = JSON.readValue(after.ruleJson(),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                });
        assertThat(stored.get("name")).isEqualTo("改名后");
        assertThat(stored.get("cooldown_seconds")).isEqualTo(60);
        assertThat(repository.count(42L)).isEqualTo(1);   // upsert 不新增行
    }

    @Test
    void sameIdAllowedAcrossUsersAndDeleteIsUserScoped() throws Exception {
        String json = JSON.writeValueAsString(fullRule());
        repository.upsert(42L, "shared_id", json, true);
        // 主键 (user_id, id)：同 id 跨用户互不冲突（TSP 每用户独立目录同构投影）
        repository.upsert(43L, "shared_id", json, false);

        assertThat(repository.rule(42L, "shared_id")).isPresent();
        assertThat(repository.rule(43L, "shared_id")).isPresent();
        assertThat(repository.rule(43L, "shared_id").orElseThrow().enabled()).isFalse();
        assertThat(repository.count(42L)).isEqualTo(1);
        assertThat(repository.count(43L)).isEqualTo(1);

        // 用户隔离谓词：删 B 不伤 A；未知 id → 0
        assertThat(repository.delete(43L, "shared_id")).isEqualTo(1);
        assertThat(repository.rule(42L, "shared_id")).isPresent();
        assertThat(repository.rule(43L, "shared_id")).isEmpty();
        assertThat(repository.delete(43L, "shared_id")).isZero();
        assertThat(repository.delete(43L, "ghost")).isZero();
    }

    @Test
    void listOrdersByCreatedAtDescThenIdDesc() throws Exception {
        String json = JSON.writeValueAsString(fullRule());
        repository.upsert(42L, "rule_b", json, true);
        repository.upsert(42L, "rule_a", json, true);
        repository.upsert(42L, "rule_c", json, true);
        // 同事务 now() 相同 → 同秒插入按 id DESC 兜底（确定性）
        assertThat(repository.rules(42L).stream().map(MonitorRuleRepository.MonitorRuleRow::id).toList())
                .containsExactly("rule_c", "rule_b", "rule_a");

        // 显式把 rule_a 的 created_at 推到未来 → created_at 倒序翻到首位
        jdbc.update("UPDATE monitor_rules SET created_at = now() + interval '1 hour' "
                + "WHERE user_id = 42 AND id = 'rule_a'");
        assertThat(repository.rules(42L).stream().map(MonitorRuleRepository.MonitorRuleRow::id).toList())
                .containsExactly("rule_a", "rule_c", "rule_b");
        // B 用户不可见 A 的规则
        assertThat(repository.rules(43L)).isEmpty();
    }
}
