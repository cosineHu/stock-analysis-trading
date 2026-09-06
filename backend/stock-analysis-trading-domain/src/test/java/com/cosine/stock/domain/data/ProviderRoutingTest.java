package com.cosine.stock.domain.data;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;

import static org.assertj.core.api.Assertions.assertThat;

/** S2（票11）：能力路由矩阵三区——fuyao 独有 / 互备 / TickFlow 独有。 */
class ProviderRoutingTest {

    @Test
    void fuyaoOnlyZone() {
        EnumSet<DataSet> fuyaoOnly = EnumSet.of(DataSet.VALUATION, DataSet.THS_INDEX, DataSet.AUCTION,
                DataSet.HOT_RANK, DataSet.LIMIT_POOL, DataSet.ANOMALY_REASON, DataSet.FUND, DataSet.MARKET_DUMP);
        assertThat(fuyaoOnly).allMatch(ds -> ProviderRouting.route(ds) == ProviderRoute.FUYAO_ONLY);
        fuyaoOnly.forEach(ds -> assertThat(ProviderRouting.primary(ds)).isEqualTo(DataProvider.FUYAO));
    }

    @Test
    void tickflowOnlyZone() {
        assertThat(ProviderRouting.route(DataSet.MINUTE_KLINE)).isEqualTo(ProviderRoute.TICKFLOW_ONLY);
        assertThat(ProviderRouting.route(DataSet.DEPTH5)).isEqualTo(ProviderRoute.TICKFLOW_ONLY);
    }

    @Test
    void failoverZoneUsesTickflowPrimaryFuyaoSecondary() {
        EnumSet<DataSet> both = EnumSet.of(DataSet.DAILY_KLINE, DataSet.SNAPSHOT,
                DataSet.ADJ_FACTOR, DataSet.FINANCIALS);
        assertThat(both).allMatch(ds -> ProviderRouting.route(ds) == ProviderRoute.FAILOVER);
        both.forEach(ds -> {
            assertThat(ProviderRouting.primary(ds)).isEqualTo(DataProvider.TICKFLOW);
            assertThat(ProviderRouting.route(ds).secondary()).contains(DataProvider.FUYAO);
        });
    }

    @Test
    void everyDataSetHasARoute() {
        assertThat(ProviderRouting.matrix().keySet())
                .containsExactlyInAnyOrderElementsOf(EnumSet.allOf(DataSet.class));
    }
}
