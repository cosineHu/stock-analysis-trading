package com.cosine.stock.domain.factor;

import java.util.Map;
import java.util.Set;

/**
 * 自定义/复合因子生命周期状态机（票 M4-06）：draft → active → watch → retired。
 *
 * <p><b>合法迁移矩阵（fail-closed）</b>——TSP store.py 仅校验 status 取值、不校验
 * 迁移路径（update_factor_status 任意改写）；本仓按工单「合法迁移/非法迁移拒止」
 * 收紧为前向矩阵（裁量声明）：
 * <pre>
 *   draft  → active | retired      （直接退役允许——创建即弃用不强迫走完全程）
 *   active → watch  | retired
 *   watch  → retired
 *   retired → ∅                    （终态，不可回迁）
 *   同态迁移 = no-op 放行（幂等重放不炸）
 * </pre>
 * 回迁（retired→watch 等）一律拒绝——误退役的因子重新编辑走 update（公式变更
 * 回 draft）而非状态回迁。编辑后状态回 draft 属系统侧迁移（save 流程直写存储，
 * 不经本矩阵）。
 */
public final class FactorLifecycle {

    public static final String DRAFT = "draft";
    public static final String ACTIVE = "active";
    public static final String WATCH = "watch";
    public static final String RETIRED = "retired";

    /** 全部合法状态（store.py STATUSES 同集合）。 */
    public static final Set<String> STATUSES = Set.of(DRAFT, ACTIVE, WATCH, RETIRED);

    private static final Map<String, Set<String>> ALLOWED = Map.of(
            DRAFT, Set.of(ACTIVE, RETIRED),
            ACTIVE, Set.of(WATCH, RETIRED),
            WATCH, Set.of(RETIRED),
            RETIRED, Set.of());

    private FactorLifecycle() {
    }

    /** 状态取值校验（非法值拒绝，先于迁移矩阵）。 */
    public static boolean isValidStatus(String status) {
        return status != null && STATUSES.contains(status);
    }

    /**
     * 迁移校验（fail-closed）：非法取值或矩阵外迁移抛 {@link IllegalArgumentException}；
     * 同态迁移（from equals to）放行。
     */
    public static void requireTransition(String from, String to) {
        if (!isValidStatus(from)) {
            throw new IllegalArgumentException("非法状态: " + from);
        }
        if (!isValidStatus(to)) {
            throw new IllegalArgumentException("非法状态: " + to);
        }
        if (from.equals(to)) {
            return;
        }
        if (!ALLOWED.get(from).contains(to)) {
            throw new IllegalArgumentException(
                    "非法生命周期迁移: " + from + " → " + to + " (合法: " + ALLOWED.get(from) + ")");
        }
    }

    /** status → 注册表 stability 联动（store.py to_spec：active=stable，其余 experimental）。 */
    public static String stabilityOf(String status) {
        return ACTIVE.equals(status)
                ? FactorSpec.STABILITY_STABLE
                : "experimental";
    }
}
