package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.CompositeStrategyStore;
import com.cosine.stock.client.exception.GuardianErrors;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 守护冠军组合创建（P2d，上游 services/guardian_combinations.py 的 Java 形态）：
 * 「低相关健康冠军 → composite 组合定义 + 守护入护」一件事。候选对的发现由
 * 守护运行时的组合扫描产出（票07：{@code mode=combinations} 复验 run 写
 * combinations.json），本执行体只做用户确认后的落地。
 *
 * <p>fail-closed 语义（上游 create_guardian_composite 同构）：
 * <ol>
 *   <li>建议对必须在最近一次组合扫描结果中（健康 + 相关性 ≤0.7）；</li>
 *   <li>enriched 日历锚可用（守护基线 data_as_of）；</li>
 *   <li>幂等：组合已存在直接返回（{@code created:false}），基线 create_baseline
 *       幂等补齐；</li>
 *   <li>上限 {@link CompositeStrategyStore#MAX_COMBOS}=50（防无限膨胀）；</li>
 *   <li>子策略校验：叶子（禁嵌套 composite，上游两阶段引用校验同款）且在册
 *       ——上游在写档后校验（失败 500），本仓前置到写档前 fail-closed（400）。</li>
 * </ol>
 *
 * <p>响应形状（上游 api/guardian.py combinations/create 同构）：
 * {@code {ok, strategy_id, created}}。
 */
@Component
public class GuardianCombinationExe {

    private static final Logger log = LoggerFactory.getLogger(GuardianCombinationExe.class);

    private final GuardianProfileStore profiles;
    private final CompositeStrategyStore compositeStore;
    private final StrategyRegistry registry;
    private final GuardianRunExe runExe;

    public GuardianCombinationExe(GuardianProfileStore profiles,
                                  CompositeStrategyStore compositeStore,
                                  StrategyRegistry registry,
                                  GuardianRunExe runExe) {
        this.profiles = profiles;
        this.compositeStore = compositeStore;
        this.registry = registry;
        this.runExe = runExe;
    }

    /**
     * 按组合建议创建 composite 组合并纳入守护（幂等）。
     *
     * @param left  建议对 a（策略 id）
     * @param right 建议对 b（策略 id）
     */
    public Map<String, Object> create(String left, String right) {
        // 1. 建议对必须在最近一次组合扫描结果中（fail-closed）
        Map<String, Object> suggestionsDoc = profiles.readCombinations();
        Map<String, Object> pair = null;
        if (suggestionsDoc != null) {
            for (Object item : orEmpty(suggestionsDoc.get("suggestions"))) {
                if (item instanceof Map<?, ?> suggestion && matches(suggestion, left, right)) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> typed = (Map<String, Object>) suggestion;
                    pair = typed;
                    break;
                }
            }
        }
        if (pair == null) {
            throw new BizException(GuardianErrors.PARAM_INVALID,
                    "该策略对不在最新组合建议中 — 请先运行组合扫描, 且双方需为健康守护策略");
        }
        // 2. enriched 日历锚（守护基线 data_as_of）
        String latestEnriched = runExe.latestEnrichedDate();
        if (latestEnriched == null) {
            throw new BizException(GuardianErrors.PARAM_INVALID,
                    "enriched 数据不可用, 无法建立守护基线");
        }
        String strategyId = CompositeStrategy.guardianComboId(left, right);

        // 3. 子策略前置校验：在册叶子（上游两阶段引用校验同款；前置到写档前）
        validateChild(left);
        validateChild(right);

        // 4. 幂等：已存在直接返回（基线 create_baseline 幂等补齐）
        if (compositeStore.find(strategyId).isPresent()) {
            ensureBaseline(strategyId, latestEnriched);
            return Map.of("ok", true, "strategy_id", strategyId, "created", false);
        }

        // 5. 上限（防无限膨胀）
        if (compositeStore.count() >= CompositeStrategyStore.MAX_COMBOS) {
            throw new BizException(GuardianErrors.PARAM_INVALID,
                    "守护组合数量已达上限 (" + CompositeStrategyStore.MAX_COMBOS
                            + "); 请删除不再使用的组合");
        }

        // 6. 落组合定义 + 入护（trailing_reference 基线，provenance 标注组合来源）
        CompositeStrategy combo = CompositeStrategy.guardianCombo(
                left, right,
                displayName(left), displayName(right));
        compositeStore.save(combo);
        ensureBaseline(strategyId, latestEnriched);
        log.info("guardian combination created: id={}, pair={}/{}", strategyId, left, right);
        return Map.of("ok", true, "strategy_id", strategyId, "created", true);
    }

    // ── 内部 ──

    private void validateChild(String strategyId) {
        if (compositeStore.find(strategyId).isPresent()) {
            throw new BizException(GuardianErrors.PARAM_INVALID,
                    "组合策略不能嵌套引用组合策略: " + strategyId);
        }
        if (registry.find(strategyId).isEmpty()) {
            throw new BizException(GuardianErrors.PARAM_INVALID,
                    "子策略不存在: " + strategyId);
        }
    }

    /** 守护基线（幂等）：trailing_reference / sharpe，provenance 标注组合来源。 */
    private void ensureBaseline(String strategyId, String latestEnriched) {
        profiles.createBaseline(strategyId, "trailing_reference", "sharpe",
                LocalDate.parse(latestEnriched).toString(), Map.of(),
                Map.of("kind", "guardian_combination"));
    }

    private String displayName(String strategyId) {
        return registry.find(strategyId)
                .map(s -> s.name() == null || s.name().isEmpty() ? strategyId : s.name())
                .orElse(strategyId);
    }

    @SuppressWarnings("unchecked")
    private static Iterable<Object> orEmpty(Object value) {
        if (value instanceof Iterable<?> it) {
            return (Iterable<Object>) it;
        }
        return Set.of();
    }

    /** 无序对匹配（上游 {item.a, item.b} == {left, right} 同构）。 */
    private static boolean matches(Map<?, ?> suggestion, String left, String right) {
        Object a = suggestion.get("a");
        Object b = suggestion.get("b");
        return (left.equals(a) && right.equals(b)) || (left.equals(b) && right.equals(a));
    }
}
