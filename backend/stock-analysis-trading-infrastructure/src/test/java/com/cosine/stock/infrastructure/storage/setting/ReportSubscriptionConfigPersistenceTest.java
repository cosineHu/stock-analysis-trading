package com.cosine.stock.infrastructure.storage.setting;

import com.cosine.stock.infrastructure.config.PersistenceConfig;
import com.cosine.stock.infrastructure.storage.AbstractPersistenceTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jdbc.test.autoconfigure.DataJdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票 M5-05 S3 持久化缝：V26 订阅两键注册面（config_definitions USER scope，
 * default 'false'/'web'）+ 订阅集合查询（{@link UserConfigValueRepository#findUserIdsByValue}
 * ——jsonb 字符串标量等值匹配、排除 SYSTEM 层 0 号用户、跨键隔离）。
 */
@DataJdbcTest
@Import({PersistenceConfig.class, UserConfigValueRepository.class})
class ReportSubscriptionConfigPersistenceTest extends AbstractPersistenceTest {

    @Autowired
    ConfigDefinitionRepository definitions;

    @Autowired
    UserConfigValueRepository userValues;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void v26RegistersSubscriptionKeysWithUserScopeAndDefaults() {
        Optional<ConfigDefinitionEntity> enabled = definitions.findById("report.subscribe.enabled");
        assertThat(enabled).isPresent();
        assertThat(enabled.get().getScope()).isEqualTo("USER");
        assertThat(enabled.get().getValueType()).isEqualTo("BOOL");
        assertThat(enabled.get().getDefaultValue()).isEqualTo("false");
        assertThat(enabled.get().getCategory()).isEqualTo("report");

        Optional<ConfigDefinitionEntity> channels = definitions.findById("report.subscribe.channels");
        assertThat(channels).isPresent();
        assertThat(channels.get().getScope()).isEqualTo("USER");
        assertThat(channels.get().getValueType()).isEqualTo("STRING");
        assertThat(channels.get().getDefaultValue()).isEqualTo("web");
        assertThat(channels.get().getValidationRule()).contains("feishu_webhook");
    }

    @Test
    void findUserIdsByValueReturnsExplicitTrueSubscribersOnly() {
        jdbc.update("DELETE FROM user_config_values WHERE config_key = 'report.subscribe.enabled'");
        try {
            userValues.upsert(7L, "report.subscribe.enabled", "true");
            userValues.upsert(8L, "report.subscribe.enabled", "false");
            userValues.upsert(9L, "report.subscribe.enabled", "true");
            userValues.upsert(7L, "other.key", "true");                 // 跨键隔离
            userValues.upsert(UserConfigValueRepository.SYSTEM_USER_ID,
                    "report.subscribe.enabled", "true");                // SYSTEM 层不进订阅集合

            List<Long> subscribers =
                    userValues.findUserIdsByValue("report.subscribe.enabled", "true");
            assertThat(subscribers).containsExactly(7L, 9L);
            assertThat(userValues.findUserIdsByValue("report.subscribe.enabled", "false"))
                    .containsExactly(8L);
            assertThat(userValues.findUserIdsByValue("report.subscribe.enabled", "missing"))
                    .isEmpty();
        } finally {
            jdbc.update("DELETE FROM user_config_values WHERE config_key = 'report.subscribe.enabled'"
                    + " OR config_key = 'other.key'");
        }
    }
}
