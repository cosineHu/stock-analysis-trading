package com.cosine.stock.domain.data;

import java.util.EnumMap;
import java.util.Map;

/**
 * 能力路由矩阵（ADR-0003 三区 + INTEGRATION-PLAN §12.11）：
 * <ul>
 *   <li>Fuyao 独有：估值 / THS指数 / 竞价 / 热榜 / 涨停池 / 异动原因 / 基金 / 全市场 dump；</li>
 *   <li>互备（TickFlow 主，Fuyao 备）：日K / 快照 / 复权因子 / 财务——
 *       TickFlow 为已验证主链（票10 tracer），Fuyao 兜底；</li>
 *   <li>TickFlow 独有：分钟K / depth5（Fuyao 无此能力）。</li>
 * </ul>
 * 纯 domain：无 Spring、无 IO。
 */
public final class ProviderRouting {

    private static final Map<DataSet, ProviderRoute> MATRIX = new EnumMap<>(DataSet.class);

    static {
        // 互备区：TickFlow 主 → Fuyao 备
        MATRIX.put(DataSet.DAILY_KLINE, ProviderRoute.FAILOVER);
        MATRIX.put(DataSet.SNAPSHOT, ProviderRoute.FAILOVER);
        MATRIX.put(DataSet.ADJ_FACTOR, ProviderRoute.FAILOVER);
        MATRIX.put(DataSet.FINANCIALS, ProviderRoute.FAILOVER);
        // Fuyao 独有区
        MATRIX.put(DataSet.VALUATION, ProviderRoute.FUYAO_ONLY);
        MATRIX.put(DataSet.THS_INDEX, ProviderRoute.FUYAO_ONLY);
        MATRIX.put(DataSet.AUCTION, ProviderRoute.FUYAO_ONLY);
        MATRIX.put(DataSet.HOT_RANK, ProviderRoute.FUYAO_ONLY);
        MATRIX.put(DataSet.LIMIT_POOL, ProviderRoute.FUYAO_ONLY);
        MATRIX.put(DataSet.ANOMALY_REASON, ProviderRoute.FUYAO_ONLY);
        MATRIX.put(DataSet.FUND, ProviderRoute.FUYAO_ONLY);
        MATRIX.put(DataSet.MARKET_DUMP, ProviderRoute.FUYAO_ONLY);
        // TickFlow 独有区
        MATRIX.put(DataSet.MINUTE_KLINE, ProviderRoute.TICKFLOW_ONLY);
        MATRIX.put(DataSet.DEPTH5, ProviderRoute.TICKFLOW_ONLY);
    }

    private ProviderRouting() {
    }

    /** 每个数据集必有路由；未登记视为编码错误。 */
    public static ProviderRoute route(DataSet dataSet) {
        ProviderRoute route = MATRIX.get(dataSet);
        if (route == null) {
            throw new IllegalStateException("no provider route for dataset " + dataSet);
        }
        return route;
    }

    /** 常态 provider（互备区即主源）。 */
    public static DataProvider primary(DataSet dataSet) {
        return route(dataSet).primary();
    }

    /** 完整矩阵快照（测试/诊断用）。 */
    public static Map<DataSet, ProviderRoute> matrix() {
        return Map.copyOf(MATRIX);
    }
}
