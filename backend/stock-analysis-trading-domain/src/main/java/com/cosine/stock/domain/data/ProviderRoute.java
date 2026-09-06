package com.cosine.stock.domain.data;

import java.util.Optional;

/**
 * 单个数据集的 provider 路由决策（三区，ADR-0003）：
 * 仅 TickFlow / 仅 Fuyao / 互备（主 + 故障切换次选）。
 */
public enum ProviderRoute {

    TICKFLOW_ONLY(DataProvider.TICKFLOW, null),
    FUYAO_ONLY(DataProvider.FUYAO, null),
    /** 互备：primary 常态使用，失败切换 secondary。 */
    FAILOVER(DataProvider.TICKFLOW, DataProvider.FUYAO);

    private final DataProvider primary;
    private final DataProvider secondary;

    ProviderRoute(DataProvider primary, DataProvider secondary) {
        this.primary = primary;
        this.secondary = secondary;
    }

    public DataProvider primary() {
        return primary;
    }

    public Optional<DataProvider> secondary() {
        return Optional.ofNullable(secondary);
    }
}
