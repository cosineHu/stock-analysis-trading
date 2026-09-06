package com.cosine.stock.domain.data;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.DataSourceErrors;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票18：数据源类型 fail-closed —— provider 白名单 + 档位校验
 * （tickflow 五档对齐 vendored tiers/tickflow-tiers.yaml；fuyao 无档位概念 → 固定 standard）。
 */
class DataSourceTypeTest {

    @Test
    void resolvesKnownProvidersCaseInsensitive() {
        assertThat(DataSourceType.from("tickflow")).isEqualTo(DataSourceType.TICKFLOW);
        assertThat(DataSourceType.from("TICKFLOW")).isEqualTo(DataSourceType.TICKFLOW);
        assertThat(DataSourceType.from("Fuyao")).isEqualTo(DataSourceType.FUYAO);
        assertThat(DataSourceType.TICKFLOW.code()).isEqualTo("tickflow");
    }

    @Test
    void rejectsBlankAndUnknownProviders() {
        assertThatThrownBy(() -> DataSourceType.from(null)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> DataSourceType.from("  ")).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> DataSourceType.from("wind")).isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrCode())
                        .isEqualTo(DataSourceErrors.PROVIDER_INVALID));
    }

    @Test
    void tickflowTiersMirrorVendoredTiersYaml() {
        assertThat(DataSourceType.TICKFLOW.validTiers())
                .containsExactlyInAnyOrder("none", "free", "starter", "pro", "expert");
        for (String tier : DataSourceType.TICKFLOW.validTiers()) {
            assertThat(DataSourceType.TICKFLOW.validateTier(tier)).isEqualTo(tier);
        }
        assertThat(DataSourceType.TICKFLOW.validateTier(" STARTER ")).isEqualTo("starter");
    }

    @Test
    void tickflowRequiresExplicitValidTier() {
        assertThatThrownBy(() -> DataSourceType.TICKFLOW.validateTier(null))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrCode())
                        .isEqualTo(DataSourceErrors.SCHEMA_INVALID));
        assertThatThrownBy(() -> DataSourceType.TICKFLOW.validateTier("premium"))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrCode())
                        .isEqualTo(DataSourceErrors.SCHEMA_INVALID))
                .hasMessageContaining("premium");
    }

    @Test
    void fuyaoHasNoTierConceptAndDefaultsToStandard() {
        assertThat(DataSourceType.FUYAO.hasTierConcept()).isFalse();
        assertThat(DataSourceType.FUYAO.validateTier(null)).isEqualTo("standard");
        assertThat(DataSourceType.FUYAO.validateTier("")).isEqualTo("standard");
        assertThat(DataSourceType.FUYAO.validateTier("standard")).isEqualTo("standard");
    }

    @Test
    void fuyaoRejectsForeignTierValues() {
        // 不臆造上游不存在的分层：非空且非 standard 一律拒
        assertThatThrownBy(() -> DataSourceType.FUYAO.validateTier("starter"))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getErrCode())
                        .isEqualTo(DataSourceErrors.SCHEMA_INVALID));
    }

    @Test
    void secretProviderKeyFollowsUserSecretsConvention() {
        assertThat(DataSourceType.secretProviderKey(42)).isEqualTo("datasource:42");
    }
}
