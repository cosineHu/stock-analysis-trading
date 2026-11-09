package com.cosine.stock.app.factor;

import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;
import com.cosine.stock.domain.factor.HeatColumns;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 热度排名因子族注册（票 M4-08，§10.1 热度因子入因子库）：经
 * {@link FactorRegistry#register} public API 运行期注册（FactorRegistry.java
 * 目录不可改——动态注册位即为此设，custom/composite 同口）。目录因子在前、
 * 动态因子追加，历史 FACTOR_COLUMNS 顺序不受影响（golden 目录快照锁 builtins()）。
 *
 * <p><b>口径（本仓新增语义，§10.1 投资科学对标，无 TSP 对拍物）</b>：
 * <ul>
 *   <li>{@code heat_rank_level} 排名水平 = 1 / 热股榜排名——值域 (0,1]，越大越热
 *       （排名 1 → 1.0），跨标的可比（scale-free）；</li>
 *   <li>{@code heat_rank_change} 排名变化率 = (前一日名次 − 当日名次) / 前一日名次
 *       ——正值代表排名提升，窗口 = 相邻交易日面板行（跳拉一日该日如实 NaN，不跨缺值插补）。</li>
 * </ul>
 *
 * <p><b>降级点亮（CONTEXT.md）</b>：kind=virtual、expression=null 走
 * {@code FactorMaterializer} 原生计算器（ret_skew_20d 同款先例），依赖列 =
 * {@link HeatColumns#RANK}（装载器按需物化）。无 fuyao key / 无累积历史 →
 * 列不入面板 → 物化跳过 → 引用面 E013 fail-closed（值恒 null 不冒充）；目录
 * 覆盖档位（FactorCoverage）按缺失依赖自动标注数据面未就绪。key 配置 + 拉取
 * 累积后列就位，因子自动点亮，无需改代码。
 */
@Component
public class HotnessFactorRegistrar {

    /** 分组名（本仓新增「热度」组——§10.1 市场级派生指标族，TSP 组表无此组）。 */
    public static final String GROUP_HEAT = "热度";

    private final FactorRegistry registry;

    public HotnessFactorRegistrar(FactorRegistry registry) {
        this.registry = registry;
        for (FactorSpec spec : specs()) {
            registry.register(spec);
        }
    }

    /** 热度因子族 spec 单一权威源（Spring 装配与测试共用同一形状）。 */
    public static List<FactorSpec> specs() {
        // 全形状构造（不经 FactorSpec.virtual 便捷工厂）：资产面 = 仅股票（fuyao
        // 热榜为 A 股票池，无 etf 热榜数据面）；expression=null 走原生计算器
        // （ret_skew_20d 同款先例）；等级因子预热 1、变化率因子预热 2。
        return List.of(
                new FactorSpec("heat_rank_level", "热度排名水平", GROUP_HEAT,
                        "1 / 热股榜排名, 值域(0,1], 越大越热; 依赖 fuyao 热榜快照累积"
                                + "(数据面未就绪时恒 null, 降级点亮)",
                        FactorSpec.Kind.VIRTUAL, 1, Set.of(HeatColumns.RANK), 1,
                        false, FactorSpec.PitSource.NONE, FactorSpec.STOCK_ONLY, true,
                        FactorSpec.DIRECTION_NONE, FactorSpec.UNIT_NONE,
                        FactorSpec.STABILITY_STABLE, null, FactorSpec.LANG_DSL),
                new FactorSpec("heat_rank_change", "热度排名变化率", GROUP_HEAT,
                        "(前一日名次 - 当日名次) / 前一日名次, 正值代表排名提升; "
                                + "窗口=相邻交易日面板行, 快照稀疏日如实 null(降级点亮)",
                        FactorSpec.Kind.VIRTUAL, 1, Set.of(HeatColumns.RANK), 2,
                        false, FactorSpec.PitSource.NONE, FactorSpec.STOCK_ONLY, true,
                        FactorSpec.DIRECTION_NONE, FactorSpec.UNIT_NONE,
                        FactorSpec.STABILITY_STABLE, null, FactorSpec.LANG_DSL));
    }
}
