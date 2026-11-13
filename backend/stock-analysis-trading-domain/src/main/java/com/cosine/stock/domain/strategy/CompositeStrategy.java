package com.cosine.stock.domain.strategy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * composite 组合策略定义（P2d 守护冠军组合；上游 guardian_combo_*.py 的
 * META["children"] + EXECUTION_BACKEND="composite" 的 Java 形态——组合不落
 * Python 源文件，落 {@code CompositeStrategyStore} 的 JSON 记录，执行语义
 * 在 {@code CompositeMerge} 纯函数，供回测与选股共用同一口径）。
 *
 * <p>引擎加载期校验同构上游两阶段引用校验（app/strategy/engine.py
 * _parse_composite_children / _validate_composite_references）：
 * <ul>
 *   <li>children 1..{@value #MAX_CHILDREN} 个（超出拒绝，信号计算成本上限）；</li>
 *   <li>child strategy_id 非空且不重复；</li>
 *   <li>weight 数值 ≥ 0；</li>
 *   <li>禁止嵌套 composite（子策略必须是叶子）——由创建入口与解析入口共同保证，
 *       本类构造期无法见到 child 定义面，运行期由调用方校验。</li>
 * </ul>
 *
 * <p>参数面（对齐上游 composite META["params"]）：{@code merge_mode}
 * （union=任一子命中即入选 / intersect=至少 min_confirm 个子命中）与
 * {@code min_confirm}（交集最少确认数，≤0 视为全部子策略）。
 *
 * @param id          组合 id（守护组合为 {@code guardian_combo_<digest>}，幂等派生）
 * @param name        展示名（守护组合 =「左名+右名」截 60）
 * @param description 描述
 * @param children    子策略清单（strategy_id + weight）
 * @param maxHoldDays 退出源投影窗口封顶（null = 上游缺省 250——仅靠信号退出时
 *                    足够大的兜底）；执行期取 max(值,1)
 */
public record CompositeStrategy(
        String id,
        String name,
        String description,
        List<Child> children,
        Integer maxHoldDays) {

    /** child 数上限（上游 MAX_COMPOSITE_CHILDREN）。 */
    public static final int MAX_CHILDREN = 8;

    /** maxHoldDays 未设时的退出投影窗口兜底（上游 strategy.py:1690 同值）。 */
    public static final int DEFAULT_MAX_HOLD = 250;

    /**
     * 子策略引用（上游 CompositeChild）：weight ≥ 0，strategy_id 非空。
     * weight=0 合法（退出投影照常生效，只是不贡献融合分）。
     */
    public record Child(String strategyId, double weight) {

        public Child {
            if (strategyId == null || strategyId.isEmpty()) {
                throw new IllegalArgumentException("composite child strategy_id must not be empty");
            }
            if (!Double.isFinite(weight) || weight < 0) {
                throw new IllegalArgumentException(
                        "composite child weight must be a number >= 0: " + strategyId);
            }
        }
    }

    public CompositeStrategy {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("composite id must not be empty");
        }
        if (name == null) {
            name = "";
        }
        if (description == null) {
            description = "";
        }
        children = children == null ? List.of() : List.copyOf(children);
        if (children.isEmpty() || children.size() > MAX_CHILDREN) {
            throw new IllegalArgumentException(
                    "composite children count must be 1.." + MAX_CHILDREN + ": " + children.size());
        }
        Set<String> seen = new HashSet<>();
        for (Child child : children) {
            if (!seen.add(child.strategyId())) {
                throw new IllegalArgumentException(
                        "composite child duplicate strategy_id: " + child.strategyId());
            }
        }
    }

    /** 组合参数 schema（merge_mode + min_confirm；与上游 META["params"] 同构）。 */
    public List<StrategyParam> paramsSchema() {
        return List.of(
                StrategyParam.string("merge_mode", "合并模式", "union"),
                StrategyParam.intParam("min_confirm", "交集最少确认数", 1, 0, MAX_CHILDREN));
    }

    /** 执行期退出投影窗口（maxHoldDays 未设/非正 → 上游缺省 250；正值取 max(值,1)）。 */
    public int effectiveMaxHold() {
        if (maxHoldDays == null || maxHoldDays <= 0) {
            return DEFAULT_MAX_HOLD;
        }
        return Math.max(maxHoldDays, 1);
    }

    /**
     * 守护组合 id 派生（幂等）：{@code guardian_combo_} + 无序对
     * (sorted(left,right)) 摘要的 16 位 hex。上游用 blake2b-8B，JDK 无此算法，
     * 以 SHA-256 前 8 字节同位替代——两实现仅摘要算法不同，幂等与无序性一致。
     */
    public static String guardianComboId(String left, String right) {
        String payload = String.join("\0",
                left.compareTo(right) <= 0 ? left : right,
                left.compareTo(right) <= 0 ? right : left);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(Character.forDigit((hash[i] >> 4) & 0xF, 16));
                hex.append(Character.forDigit(hash[i] & 0xF, 16));
            }
            return "guardian_combo_" + hex;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 守护组合工厂：双子等权 0.5、名 =「左名+右名」截 60（上游 create 同构）。 */
    public static CompositeStrategy guardianCombo(String left, String right,
                                                  String leftName, String rightName) {
        String name = ((leftName == null || leftName.isEmpty() ? left : leftName)
                + "+" + (rightName == null || rightName.isEmpty() ? right : rightName));
        return new CompositeStrategy(guardianComboId(left, right),
                name.length() > 60 ? name.substring(0, 60) : name,
                "守护冠军低相关组合 (自动生成, 来源见守护页)",
                List.of(new Child(left, 0.5), new Child(right, 0.5)),
                null);
    }
}
