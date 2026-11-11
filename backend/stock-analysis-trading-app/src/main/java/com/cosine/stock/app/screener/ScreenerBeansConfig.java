package com.cosine.stock.app.screener;

import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.builtin.ActiveLimitGeneStrategy;
import com.cosine.stock.domain.strategy.builtin.BollBreakoutStrategy;
import com.cosine.stock.domain.strategy.builtin.BreakoutNewHigh60dStrategy;
import com.cosine.stock.domain.strategy.builtin.BrokenBoardRecoveryStrategy;
import com.cosine.stock.domain.strategy.builtin.BullishAlignmentStrategy;
import com.cosine.stock.domain.strategy.builtin.ConsecutiveLimitUpsStrategy;
import com.cosine.stock.domain.strategy.builtin.FactorRankResearchStrategy;
import com.cosine.stock.domain.strategy.builtin.HighTurnoverSurgeStrategy;
import com.cosine.stock.domain.strategy.builtin.LimitUpMomentumStrategy;
import com.cosine.stock.domain.strategy.builtin.LongLowerShadowReversalStrategy;
import com.cosine.stock.domain.strategy.builtin.LowVolatilityLeaderStrategy;
import com.cosine.stock.domain.strategy.builtin.MaConvergenceBreakoutStrategy;
import com.cosine.stock.domain.strategy.builtin.MaGoldenCrossStrategy;
import com.cosine.stock.domain.strategy.builtin.MacdBelowZeroRevivalStrategy;
import com.cosine.stock.domain.strategy.builtin.MacdGoldenStrategy;
import com.cosine.stock.domain.strategy.builtin.NDayLowReversalStrategy;
import com.cosine.stock.domain.strategy.builtin.NearLimitUpStrategy;
import com.cosine.stock.domain.strategy.builtin.OversoldBounceStrategy;
import com.cosine.stock.domain.strategy.builtin.OversoldReversalStrategy;
import com.cosine.stock.domain.strategy.builtin.PlatformConsolidationBreakoutStrategy;
import com.cosine.stock.domain.strategy.builtin.PullbackMa20BounceStrategy;
import com.cosine.stock.domain.strategy.builtin.PullbackToSupportStrategy;
import com.cosine.stock.domain.strategy.builtin.RsiMidlinePullbackStrategy;
import com.cosine.stock.domain.strategy.builtin.StrongOpenStrategy;
import com.cosine.stock.domain.strategy.builtin.TrendBreakoutStrategy;
import com.cosine.stock.domain.strategy.builtin.VolumePriceSurgeStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * screener 装配（票 M2-07）：策略注册表单例（编排/批量/目录共用同一实例）。
 *
 * <p>与 {@code StrategyRegistry.withBuiltinDefaults()} 同源 26 个 builtin，<b>唯一差异</b>：
 * {@code FactorRankResearchStrategy} 注入<b>共享</b> {@link FactorRegistry} 单例（含运行期
 * 注册的用户自定义 uf_ / 复合 cf_ 因子）。TSP v0.3.35 起 {@code factor_rank_research} 的
 * scoring 支持注册因子作矩阵特征；用默认实例（内置注册表快照）会让用户因子
 * 「unknown factor」fail-closed——故 app 装配必须传共享单例。其余 25 个策略无注册表依赖。
 */
@Configuration(proxyBeanMethods = false)
public class ScreenerBeansConfig {

    @Bean
    public StrategyRegistry strategyRegistry(FactorRegistry factorRegistry) {
        List<BuiltinStrategy> strategies = new ArrayList<>(List.of(
                new ActiveLimitGeneStrategy(),
                new BollBreakoutStrategy(),
                new BreakoutNewHigh60dStrategy(),
                new BrokenBoardRecoveryStrategy(),
                new BullishAlignmentStrategy(),
                new ConsecutiveLimitUpsStrategy(),
                new HighTurnoverSurgeStrategy(),
                new LimitUpMomentumStrategy(),
                new LongLowerShadowReversalStrategy(),
                new LowVolatilityLeaderStrategy(),
                new MaConvergenceBreakoutStrategy(),
                new MaGoldenCrossStrategy(),
                new MacdBelowZeroRevivalStrategy(),
                new MacdGoldenStrategy(),
                new NDayLowReversalStrategy(),
                new NearLimitUpStrategy(),
                new OversoldBounceStrategy(),
                new OversoldReversalStrategy(),
                new PlatformConsolidationBreakoutStrategy(),
                new PullbackMa20BounceStrategy(),
                new PullbackToSupportStrategy(),
                new RsiMidlinePullbackStrategy(),
                new StrongOpenStrategy(),
                new TrendBreakoutStrategy(),
                new VolumePriceSurgeStrategy()));
        strategies.add(new FactorRankResearchStrategy(factorRegistry));
        return StrategyRegistry.of(strategies);
    }
}
