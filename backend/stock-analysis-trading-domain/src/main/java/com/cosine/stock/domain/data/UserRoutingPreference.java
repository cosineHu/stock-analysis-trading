package com.cosine.stock.domain.data;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * 用户级数据集路由偏好（票18，纯 domain）：在票11 全局能力路由矩阵
 * {@link ProviderRouting} 之上的只读叠加层——用户对某 dataset 显式选择了 provider
 * 则优先生效，未设置则落回全局矩阵主源。
 *
 * <p>用途边界（AC3）：用户偏好<b>只影响用户触发的按需取数</b>；全局管道
 * （IntradayQuotePoller / PostMarketPipeline 等）继续只读全局矩阵与 SYSTEM 凭证池。
 * 本类为纯函数：不修改入参 Map，更不可能触碰 ProviderRouting 的静态矩阵。
 */
public final class UserRoutingPreference {

    /** 路由来源：USER = 用户显式偏好；GLOBAL = 票11 全局矩阵兜底。 */
    public enum Source { USER, GLOBAL }

    private UserRoutingPreference() {
    }

    /**
     * 单数据集生效 provider：用户偏好优先，否则全局矩阵主源。
     * 全局矩阵对每个 dataset 必有路由（ProviderRouting 契约），故永不落空。
     */
    public static DataProvider effectiveProvider(DataSet dataSet, Map<DataSet, DataProvider> userRoutes) {
        return effectiveWithSource(dataSet, userRoutes).provider();
    }

    /** 单数据集生效路由 + 来源（诊断/展示用）。 */
    public static EffectiveRoute effectiveWithSource(DataSet dataSet, Map<DataSet, DataProvider> userRoutes) {
        DataProvider user = userRoutes == null ? null : userRoutes.get(dataSet);
        if (user != null) {
            return new EffectiveRoute(dataSet, user, Source.USER);
        }
        return new EffectiveRoute(dataSet, ProviderRouting.primary(dataSet), Source.GLOBAL);
    }

    /** 全数据集生效路由快照（用户偏好叠加在全局矩阵之上）。 */
    public static Map<DataSet, EffectiveRoute> effectiveAll(Map<DataSet, DataProvider> userRoutes) {
        Map<DataSet, EffectiveRoute> out = new EnumMap<>(DataSet.class);
        for (DataSet dataSet : DataSet.values()) {
            out.put(dataSet, effectiveWithSource(dataSet, userRoutes));
        }
        return Map.copyOf(out);
    }

    /** 全局矩阵未被触碰的守卫断言（AC3 测试用语义，这里提供可复用的纯校验）。 */
    public static Optional<DataProvider> globalPrimary(DataSet dataSet) {
        return Optional.of(ProviderRouting.primary(dataSet));
    }

    /** 单条生效路由（dataset → provider + 来源）。 */
    public record EffectiveRoute(DataSet dataSet, DataProvider provider, Source source) {
    }
}
