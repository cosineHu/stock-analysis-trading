package com.cosine.stock.domain.factor;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 因子输入列集（票 M4-05）：因子平台在本里程碑数据面上的列边界声明。
 *
 * <p>{@link #PANEL_COLUMNS} = 票 M4-04 后的面板 bar 数值列全集（48 列，名称逐一
 * 镜像 app 层 {@code ScreenerFields.barColumns()} + {@code StrategyBar}，由 app
 * 测试锁定两侧不漂移）；{@link #AVAILABLE_COLUMNS} = 数据面实际可用列 =
 * PANEL_COLUMNS − {@code turnover_rate}（enriched 列存在但生产管道未接线——
 * 需历史时点流通股本、不可回推，值恒 null，CONTEXT.md「降级点亮」）。
 * 财务 PIT 7 列（pb_latest 等）不在面板上，由 {@link FactorCoverage} 按依赖
 * 推导自然降级。
 */
public final class FactorInputs {

    /** 面板 bar 数值列全集（48 列；定义序镜像 ScreenerFields/StrategyBar）。 */
    public static final List<String> PANEL_COLUMNS = List.of(
            "open", "high", "low", "close", "volume", "amount",
            "raw_close", "raw_high", "raw_low", "turnover_rate",
            "consecutive_limit_ups", "consecutive_limit_downs", "change_pct",
            "ma5", "ma10", "ma20", "ma30", "ma60",
            "vol_ma5", "vol_ratio_5d", "macd_dif", "macd_dea", "macd_hist",
            "rsi_6", "rsi_14", "rsi_24", "boll_upper", "boll_lower",
            "kdj_k", "kdj_d", "kdj_j", "atr_14",
            "momentum_5d", "momentum_10d", "momentum_20d", "momentum_30d", "momentum_60d",
            "ema5", "ema10", "ema20", "ema30", "ema60",
            "annual_vol_20d", "amplitude", "prev_close", "vol_ma10",
            "high_60d", "low_60d");

    /** 数据面未接线列（turnover 系 6 因子的降级根因；接线后此列移出即点亮）。 */
    public static final Set<String> NOT_WIRED = Set.of("turnover_rate");

    /** 数据面实际可用输入列（47 列 = 48 − turnover_rate）。 */
    public static final Set<String> AVAILABLE_COLUMNS = PANEL_COLUMNS.stream()
            .filter(c -> !NOT_WIRED.contains(c))
            .collect(Collectors.toUnmodifiableSet());

    /** 面板列集 Set 形态（内置 virtual 表达式的内部标识符宇宙，编译用）。 */
    public static final Set<String> PANEL_COLUMNS_SET = Set.copyOf(PANEL_COLUMNS);

    private FactorInputs() {
    }
}
