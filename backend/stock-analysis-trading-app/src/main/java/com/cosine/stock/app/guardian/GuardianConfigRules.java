package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 守护配置规则核（纯函数，无 IO）：5 键 fail-closed 校验、PATCH 局部合并、
 * watch/retire 联动重置。语义逐条对偶上游 preferences.py:832-898 +
 * api/guardian.py:33-40（PATCH Pydantic 层），常量与开闭区间偏离即语义
 * 偏离——上游 watch 与 retire 的区间本就不对称（watch 开区间 (0,1)，
 * retire 半开 (0,1]），原样保留：
 *
 * <ul>
 *   <li>{@code guardian.schedule_enabled} BOOL，默认 false；</li>
 *   <li>{@code guardian.watch_pct} ∈ (0,1)，默认 0.2；</li>
 *   <li>{@code guardian.retire_pct} ∈ (0,1] 且必须 &gt; watch，默认 0.5；</li>
 *   <li>{@code guardian.k_max} ∈ [2,4]，默认 4；</li>
 *   <li>{@code guardian.lab_mined_slot_limit} ∈ [0,50]，默认 10，0=不限。</li>
 * </ul>
 *
 * <p><b>联动重置</b>（上游 preferences.py:840-841 同款）：合并后
 * watch ≥ retire 时双双回默认 0.2/0.5——不是拒绝而是重置，历史行为契约。
 */
public final class GuardianConfigRules {

    /** 5 键视图（不可变快照，GET /config 与各消费面共用）。 */
    public record GuardianConfig(boolean scheduleEnabled, double watchPct,
                                 double retirePct, int kMax, int labMinedSlotLimit) {

        public static final GuardianConfig DEFAULTS =
                new GuardianConfig(false, 0.2, 0.5, 4, 10);

        /** snake 契约键视图（GET /config 响应逐键，前端 GuardianConfig 类型镜像）。 */
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("guardian_schedule_enabled", scheduleEnabled);
            m.put("guardian_watch_pct", watchPct);
            m.put("guardian_retire_pct", retirePct);
            m.put("guardian_k_max", kMax);
            m.put("guardian_lab_mined_slot_limit", labMinedSlotLimit);
            return m;
        }
    }

    public static final Set<String> PATCH_KEYS = Set.of(
            "guardian_schedule_enabled", "guardian_watch_pct", "guardian_retire_pct",
            "guardian_k_max", "guardian_lab_mined_slot_limit");

    private GuardianConfigRules() {
    }

    /**
     * PATCH 合并：未出现的键沿用 current，出现的键 fail-closed 校验后替换，
     * 最后整体跑不变量（联动重置）。非法键 / 空体 → 400（上游 extra=forbid
     * 与空 patch 400 同语义）。
     *
     * @return 合并并整定后的配置 + 实际发生变化的键集（持久化面只写变化键）
     */
    public static Result patch(GuardianConfig current, Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw new BizException("GUARDIAN-CFG-001", "config patch 不能为空");
        }
        for (String key : body.keySet()) {
            if (!PATCH_KEYS.contains(key)) {
                throw new BizException("GUARDIAN-CFG-002", "未知配置键: " + key);
            }
        }
        boolean scheduleEnabled = boolOr(current.scheduleEnabled(), body,
                "guardian_schedule_enabled");
        double watchPct = pctOr(current.watchPct(), body, "guardian_watch_pct", false);
        double retirePct = pctOr(current.retirePct(), body, "guardian_retire_pct", true);
        int kMax = intOr(current.kMax(), body, "guardian_k_max", 2, 4);
        int slot = intOr(current.labMinedSlotLimit(), body,
                "guardian_lab_mined_slot_limit", 0, 50);
        GuardianConfig merged = normalize(new GuardianConfig(
                scheduleEnabled, watchPct, retirePct, kMax, slot));
        Set<String> changed = new LinkedHashSet<>();
        if (merged.scheduleEnabled() != current.scheduleEnabled()) {
            changed.add("guardian_schedule_enabled");
        }
        if (Double.compare(merged.watchPct(), current.watchPct()) != 0) {
            changed.add("guardian_watch_pct");
        }
        if (Double.compare(merged.retirePct(), current.retirePct()) != 0) {
            changed.add("guardian_retire_pct");
        }
        if (merged.kMax() != current.kMax()) {
            changed.add("guardian_k_max");
        }
        if (merged.labMinedSlotLimit() != current.labMinedSlotLimit()) {
            changed.add("guardian_lab_mined_slot_limit");
        }
        return new Result(merged, changed);
    }

    public record Result(GuardianConfig config, Set<String> changedKeys) {
    }

    /** 全量整定（读取面也走这里：历史数据违反不变量时联动重置兜底）。 */
    public static GuardianConfig normalize(GuardianConfig c) {
        double watch = rangeOrReset(c.watchPct(), 0, 1, false);
        double retire = rangeOrReset(c.retirePct(), 0, 1, true);
        int kMax = (c.kMax() >= 2 && c.kMax() <= 4) ? c.kMax() : GuardianConfig.DEFAULTS.kMax();
        int slot = (c.labMinedSlotLimit() >= 0 && c.labMinedSlotLimit() <= 50)
                ? c.labMinedSlotLimit() : GuardianConfig.DEFAULTS.labMinedSlotLimit();
        if (watch >= retire) {
            watch = GuardianConfig.DEFAULTS.watchPct();
            retire = GuardianConfig.DEFAULTS.retirePct();
        }
        return new GuardianConfig(c.scheduleEnabled(), watch, retire, kMax, slot);
    }

    // ── 解析与校验原语 ──

    private static boolean boolOr(boolean current, Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null) {
            return current;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(v).trim().toLowerCase();
        if ("true".equals(s)) {
            return true;
        }
        if ("false".equals(s)) {
            return false;
        }
        throw new BizException("GUARDIAN-CFG-003", key + " 须为布尔值");
    }

    /** pct 解析：watch 开区间 (0,1)；retire 半开 (0,1]。 */
    private static double pctOr(double current, Map<String, Object> body,
                                String key, boolean allowOne) {
        Object v = body.get(key);
        if (v == null) {
            return current;
        }
        double d;
        try {
            d = Double.parseDouble(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new BizException("GUARDIAN-CFG-004", key + " 须为数值");
        }
        boolean ok = d > 0 && d < 1 || (allowOne && d == 1);
        if (!ok) {
            throw new BizException("GUARDIAN-CFG-005",
                    key + " 须在 (0," + (allowOne ? "1]" : "1") + ") 内");
        }
        return d;
    }

    private static int intOr(int current, Map<String, Object> body, String key,
                             int min, int max) {
        Object v = body.get(key);
        if (v == null) {
            return current;
        }
        if (v instanceof Boolean) {
            throw new BizException("GUARDIAN-CFG-006", key + " 须为整数");
        }
        int i;
        try {
            i = Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new BizException("GUARDIAN-CFG-006", key + " 须为整数");
        }
        if (i < min || i > max) {
            throw new BizException("GUARDIAN-CFG-007", key + " 须在 [" + min + "," + max + "] 内");
        }
        return i;
    }

    /** 读取面兜底：越界值回默认（上游缺键回退默认同方向），不抛。 */
    private static double rangeOrReset(double v, double lo, double hi, boolean allowOne) {
        boolean ok = v > lo && v < hi || (allowOne && v == hi);
        return ok ? v : (allowOne ? GuardianConfig.DEFAULTS.retirePct()
                : GuardianConfig.DEFAULTS.watchPct());
    }
}
