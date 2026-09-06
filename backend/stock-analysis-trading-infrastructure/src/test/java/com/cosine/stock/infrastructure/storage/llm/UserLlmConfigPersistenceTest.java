package com.cosine.stock.infrastructure.storage.llm;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票16 S3：user_llm_configs 往返（jsonb params / is_default / UNIQUE(user_id, name)）
 * 与 ai_usage_logs 写读（tokens 可空）。
 */
@DataJdbcTest
@Import(PersistenceConfig.class)
class UserLlmConfigPersistenceTest extends AbstractPersistenceTest {

    @Autowired
    UserLlmConfigRepository repository;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void roundTripsConfigWithJsonbParamsAndFlags() {
        UserLlmConfigEntity saved = repository.save(new UserLlmConfigEntity(
                42L, "deepseek-main", "deepseek", "https://api.deepseek.com/v1",
                "deepseek-chat", "{\"temperature\":0.7}", "REPORT", true, true));

        assertThat(saved.getId()).isNotNull();

        UserLlmConfigEntity loaded = repository.findById(saved.getId()).orElseThrow();
        assertThat(loaded.getUserId()).isEqualTo(42L);
        assertThat(loaded.getName()).isEqualTo("deepseek-main");
        assertThat(loaded.getProviderType()).isEqualTo("deepseek");
        assertThat(loaded.getBaseUrl()).isEqualTo("https://api.deepseek.com/v1");
        assertThat(loaded.getModelName()).isEqualTo("deepseek-chat");
        assertThat(loaded.getParams()).contains("\"temperature\": 0.7");
        assertThat(loaded.getPurpose()).isEqualTo("REPORT");
        assertThat(loaded.isEnabled()).isTrue();
        assertThat(loaded.isDefault()).isTrue();
        assertThat(loaded.getCreatedAt()).isNotNull();
        assertThat(loaded.getUpdatedAt()).isNotNull();

        // 更新走 id 保留路径（不新增行）
        loaded.applyUpdate("deepseek-renamed", "deepseek", loaded.getBaseUrl(),
                "deepseek-reasoner", null, "DEFAULT", false, false);
        repository.save(loaded);
        assertThat(repository.count()).isEqualTo(1);
        UserLlmConfigEntity updated = repository.findById(saved.getId()).orElseThrow();
        assertThat(updated.getName()).isEqualTo("deepseek-renamed");
        assertThat(updated.isEnabled()).isFalse();
        assertThat(updated.isDefault()).isFalse();
        assertThat(updated.getParams()).isNull();
    }

    @Test
    void enforcesUniqueUserName() {
        repository.save(new UserLlmConfigEntity(
                7L, "dup", "ollama", "http://127.0.0.1:11434/v1", "llama3", null, "DEFAULT", true, false));
        // 唯一约束拒绝同用户同名（事务内触发约束后即回滚本方法，拆分用例隔离）
        assertThatThrownBy(() -> repository.save(new UserLlmConfigEntity(
                7L, "dup", "ollama", "http://127.0.0.1:11434/v1", "qwen3", null, "REPORT", true, false)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void differentUsersMayShareConfigName() {
        repository.save(new UserLlmConfigEntity(
                7L, "dup", "ollama", "http://127.0.0.1:11434/v1", "llama3", null, "DEFAULT", true, false));
        repository.save(new UserLlmConfigEntity(
                8L, "dup", "ollama", "http://127.0.0.1:11434/v1", "llama3", null, "DEFAULT", true, false));
        assertThat(repository.count()).isEqualTo(2);
    }

    @Test
    void enabledAndPurposeQueriesFilterRows() {
        repository.save(new UserLlmConfigEntity(
                9L, "on", "deepseek", "https://api.deepseek.com/v1", "deepseek-chat", null, "REPORT", true, false));
        repository.save(new UserLlmConfigEntity(
                9L, "off", "deepseek", "https://api.deepseek.com/v1", "deepseek-chat", null, "REPORT", false, false));
        repository.save(new UserLlmConfigEntity(
                9L, "def", "kimi", "https://api.moonshot.cn/v1", "moonshot-v1-8k", null, "DEFAULT", true, true));

        assertThat(repository.findByUserIdAndEnabledTrueAndPurpose(9L, "REPORT")).hasSize(1);
        assertThat(repository.findByUserIdAndEnabledTrueAndPurpose(9L, "DEFAULT")).hasSize(1);
        assertThat(repository.findByUserIdAndId(9L, 999L)).isEmpty();
    }

    @Test
    void usageLogInsertsAndQueriesWithNullableTokens() {
        LlmUsageLogStore store = new LlmUsageLogStore(jdbc);

        store.record(new LlmUsageLogStore.UsageEntry(11L, "deepseek", "deepseek-chat", "REPORT",
                1, 1, 2, 123L));
        store.record(new LlmUsageLogStore.UsageEntry(11L, "ollama", "llama3", "RESEARCH_AGENT",
                null, null, null, 456L));
        store.record(new LlmUsageLogStore.UsageEntry(12L, "kimi", "moonshot-v1-8k", "REPORT",
                3, 5, 8, 789L));

        var mine = store.recent(11L, 10);
        assertThat(mine).hasSize(2);
        assertThat(mine.get(0).modelName()).isEqualTo("llama3");          // 新→旧
        assertThat(mine.get(0).totalTokens()).isNull();                    // 上游无 usage 如实 NULL
        assertThat(mine.get(0).latencyMs()).isEqualTo(456L);
        assertThat(mine.get(1).totalTokens()).isEqualTo(2);
        assertThat(mine.get(1).promptTokens()).isEqualTo(1);
        assertThat(mine.get(1).purpose()).isEqualTo("REPORT");

        // limit 生效 + 用户隔离
        assertThat(store.recent(11L, 1)).hasSize(1);
        assertThat(store.recent(12L, 10)).hasSize(1);
        assertThat(store.latest(11L).orElseThrow().providerType()).isEqualTo("ollama");
    }
}
