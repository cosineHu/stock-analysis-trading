package com.cosine.stock.domain.strategy;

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

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * 策略注册表（票 M2-06）：id → 策略，fail-closed 查找（未注册 id 抛
 * {@link IllegalArgumentException}，不静默降级），{@link #all()} 按 id 升序
 * 供 /api/screener/strategies 列表（ticket 07 消费）。
 */
public final class StrategyRegistry {

    private final SortedMap<String, BuiltinStrategy> byId;

    private StrategyRegistry(Collection<BuiltinStrategy> strategies) {
        Map<String, BuiltinStrategy> map = new LinkedHashMap<>();
        for (BuiltinStrategy s : strategies) {
            if (map.putIfAbsent(s.id(), s) != null) {
                throw new IllegalArgumentException("duplicate strategy id: " + s.id());
            }
        }
        this.byId = new TreeMap<>(map);
    }

    public static StrategyRegistry of(Collection<BuiltinStrategy> strategies) {
        return new StrategyRegistry(strategies);
    }

    /** 26 个 vendored builtin 的全量注册。 */
    public static StrategyRegistry withBuiltinDefaults() {
        return of(List.of(
                new ActiveLimitGeneStrategy(),
                new BollBreakoutStrategy(),
                new BreakoutNewHigh60dStrategy(),
                new BrokenBoardRecoveryStrategy(),
                new BullishAlignmentStrategy(),
                new ConsecutiveLimitUpsStrategy(),
                new FactorRankResearchStrategy(),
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
    }

    /** fail-closed 查找：未注册 id 直接抛出。 */
    public BuiltinStrategy get(String id) {
        BuiltinStrategy s = byId.get(id);
        if (s == null) {
            throw new IllegalArgumentException("unknown strategy id: " + id);
        }
        return s;
    }

    /** 可空查找。 */
    public Optional<BuiltinStrategy> find(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    /** 全部策略（id 升序）。 */
    public List<BuiltinStrategy> all() {
        return List.copyOf(byId.values());
    }

    public int size() {
        return byId.size();
    }
}
