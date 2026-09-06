package com.cosine.stock.domain.data;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.DataSourceErrors;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 票18：用户路由偏好纯函数 —— 用户偏好覆盖全局矩阵、未设置落回全局、
 * 全局矩阵（票11）永不被修改（AC3）。
 */
class UserRoutingPreferenceTest {

    @Test
    void userRouteOverridesGlobalMatrix() {
        Map<DataSet, DataProvider> userRoutes = Map.of(DataSet.DAILY_KLINE, DataProvider.FUYAO);

        assertThat(UserRoutingPreference.effectiveProvider(DataSet.DAILY_KLINE, userRoutes))
                .isEqualTo(DataProvider.FUYAO);
        UserRoutingPreference.EffectiveRoute route =
                UserRoutingPreference.effectiveWithSource(DataSet.DAILY_KLINE, userRoutes);
        assertThat(route.source()).isEqualTo(UserRoutingPreference.Source.USER);
        assertThat(route.provider()).isEqualTo(DataProvider.FUYAO);
    }

    @Test
    void unsetDatasetFallsBackToGlobalMatrix() {
        Map<DataSet, DataProvider> userRoutes = Map.of(DataSet.DAILY_KLINE, DataProvider.FUYAO);

        // SNAPSHOT 未设置偏好 → 全局矩阵 FAILOVER 主源 TickFlow
        UserRoutingPreference.EffectiveRoute snapshot =
                UserRoutingPreference.effectiveWithSource(DataSet.SNAPSHOT, userRoutes);
        assertThat(snapshot.provider()).isEqualTo(DataProvider.TICKFLOW);
        assertThat(snapshot.source()).isEqualTo(UserRoutingPreference.Source.GLOBAL);

        // Fuyao 独有区（VALUATION）与 TickFlow 独有区（MINUTE_KLINE）同样落回全局
        assertThat(UserRoutingPreference.effectiveProvider(DataSet.VALUATION, userRoutes))
                .isEqualTo(ProviderRouting.primary(DataSet.VALUATION));
        assertThat(UserRoutingPreference.effectiveProvider(DataSet.MINUTE_KLINE, userRoutes))
                .isEqualTo(ProviderRouting.primary(DataSet.MINUTE_KLINE));
    }

    @Test
    void globalMatrixIsNeverMutatedByUserPreferences() {
        Map<DataSet, ProviderRoute> globalBefore = ProviderRouting.matrix();

        // 用户对互备区三个数据集全部反向选择
        Map<DataSet, DataProvider> userRoutes = new EnumMap<>(DataSet.class);
        userRoutes.put(DataSet.DAILY_KLINE, DataProvider.FUYAO);
        userRoutes.put(DataSet.SNAPSHOT, DataProvider.FUYAO);
        userRoutes.put(DataSet.ADJ_FACTOR, DataProvider.FUYAO);
        userRoutes.put(DataSet.FINANCIALS, DataProvider.FUYAO);
        UserRoutingPreference.effectiveAll(userRoutes);

        // 全局矩阵快照逐条不变（AC3：两套路由并存不冲突）
        assertThat(ProviderRouting.matrix()).containsAllEntriesOf(globalBefore);
        assertThat(ProviderRouting.matrix()).isEqualTo(globalBefore);
        assertThat(ProviderRouting.primary(DataSet.DAILY_KLINE)).isEqualTo(DataProvider.TICKFLOW);
        assertThat(ProviderRouting.route(DataSet.SNAPSHOT)).isEqualTo(ProviderRoute.FAILOVER);
    }

    @Test
    void effectiveAllCoversEveryDatasetExactlyOnce() {
        Map<DataSet, UserRoutingPreference.EffectiveRoute> all =
                UserRoutingPreference.effectiveAll(Map.of());
        assertThat(all).hasSize(DataSet.values().length);
        assertThat(all.get(DataSet.MINUTE_KLINE).provider()).isEqualTo(DataProvider.TICKFLOW);
        assertThat(all.get(DataSet.MARKET_DUMP).provider()).isEqualTo(DataProvider.FUYAO);
    }

    @Test
    void nullUserRoutesIsSafe() {
        assertThat(UserRoutingPreference.effectiveProvider(DataSet.SNAPSHOT, null))
                .isEqualTo(ProviderRouting.primary(DataSet.SNAPSHOT));
    }
}
