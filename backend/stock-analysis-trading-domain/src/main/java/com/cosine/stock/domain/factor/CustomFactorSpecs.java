package com.cosine.stock.domain.factor;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 自定义/复合因子 → 注册表 spec 装配（票 M4-06，store.py {@code to_spec}/
 * {@code register_definition} 的 Java 对应物）。
 *
 * <p><b>注册表运行期 id 方案（票06 裁量声明）</b>：TSP 为单用户文件体系，因子
 * id 即全局 id；本仓 FactorRegistry 为单例共享（{@code FactorBeansConfig} 确认
 * 装配形态），多用户自定义因子同表注册——运行期 id = {@code u{userId}_{factorId}}
 * 前缀防撞，保存即全局可求值、目录/列表面按 user 过滤（工单给出的最小可行方案）。
 * 目录（GET /api/factors、/factor/columns）暴露运行期 id，DSL 公式与 composite
 * 成员以运行期 id 引用自定义因子（含本用户的）；API CRUD 路径/响应用用户面
 * factorId，前缀为注册表内部细节。
 *
 * <p><b>求值承载</b>：custom 的 spec.expression = 公式文本本身（FactorMaterializer
 * 编译求值）；composite = 成员加权截面 zscore 和的 DSL 渲染 {@code w*zscore(m) + …}
 * （TSP composite 求值语义 Σ wᵢ·zscore(memberᵢ) 的同构表达）。依赖 = 编译期展开、
 * 预热 = 编译推导（custom/composite 同路）。
 *
 * <p><b>越权引用拒止（fail-closed）</b>：注册表共享下他用户因子 id 编译可过——
 * 公式引用与 composite 成员经 {@code u{digits}_} 前缀属主解析，非本用户直接拒绝。
 *
 * <p><b>循环引用</b>（store.py composite 链式 seen-walk 对应物）：依赖展开式环检测
 * 有晚绑定盲区——A 存在时注册 B→A，随后 A 更新引用 B，双方展开依赖均看不到环。
 * 本类以<b>直接引用链</b> DFS（已注册 CUSTOM/COMPOSITE spec 的 expression 重编译取
 * referencedFactors，链只经 CUSTOM/COMPOSITE 蔓延）显式拦环，保存期拒绝。
 */
public final class CustomFactorSpecs {

    /** 用户面 id 模式（store.py CUSTOM_ID_PATTERN/COMPOSITE_ID_PATTERN 逐字移植）。 */
    public static final Pattern CUSTOM_ID_PATTERN = Pattern.compile("^uf_[a-z0-9_]{1,40}$");
    public static final Pattern COMPOSITE_ID_PATTERN = Pattern.compile("^cf_[a-z0-9_]{1,40}$");
    /** composite 成员数上限（store.py MAX_COMPOSITE_MEMBERS）。 */
    public static final int MAX_COMPOSITE_MEMBERS = 8;

    private static final String DEFAULT_CUSTOM_GROUP = "自定义";
    private static final String DEFAULT_COMPOSITE_GROUP = "组合";

    private CustomFactorSpecs() {
    }

    /** 注册表运行期 id（多用户防撞前缀）。 */
    public static String registryId(long userId, String factorId) {
        return "u" + userId + "_" + factorId;
    }

    /** 运行期 id 是否为本用户自定义因子；是则解出用户面 factorId。 */
    public static java.util.Optional<String> ownFactorId(String registryId, long userId) {
        String prefix = "u" + userId + "_";
        if (registryId != null && registryId.startsWith(prefix)) {
            return java.util.Optional.of(registryId.substring(prefix.length()));
        }
        return java.util.Optional.empty();
    }

    /** 运行期 id 的属主解析（{@code u{digits}_} 前缀；非该形态 = 空 = 内置/基准列）。 */
    public static java.util.OptionalLong ownUserIdOf(String registryId) {
        if (registryId == null || !registryId.startsWith("u") || registryId.length() < 3) {
            return java.util.OptionalLong.empty();
        }
        int end = registryId.indexOf('_', 1);
        if (end <= 1) {
            return java.util.OptionalLong.empty();
        }
        try {
            return java.util.OptionalLong.of(Long.parseLong(registryId.substring(1, end)));
        } catch (NumberFormatException e) {
            return java.util.OptionalLong.empty();
        }
    }

    /**
     * composite 成员加权 zscore 和的 DSL 渲染（store.py formula_text 同形态；
     * 权重 {@code %g} 风格最短表示）。
     */
    public static String compositeExpression(Map<String, Double> members) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Double> e : members.entrySet()) {
            if (sb.length() > 0) {
                sb.append(" + ");
            }
            sb.append(formatWeight(e.getValue())).append("*zscore(").append(e.getKey()).append(")");
        }
        return sb.toString();
    }

    /**
     * Python f"{w:g}" 风格：整数无小数点，其余最短有效表示。小量级（|v|&lt;1e-3
     * 且非 0）走 {@link BigDecimal#stripTrailingZeros}.toPlainString——Java
     * String.valueOf 会给 1.0E-5 科学计数法形态，过不了 DSL 词法的数字字面量。
     */
    static String formatWeight(double weight) {
        if (weight == Math.rint(weight) && Math.abs(weight) < 1e15) {
            return Long.toString((long) weight);
        }
        if (weight != 0.0 && Math.abs(weight) < 1e-3) {
            return java.math.BigDecimal.valueOf(weight).stripTrailingZeros().toPlainString();
        }
        String plain = String.valueOf(weight);
        return plain.endsWith(".0") ? plain.substring(0, plain.length() - 2) : plain;
    }

    /**
     * 定义 → 注册表 spec（store.py to_spec 语义；校验失败抛
     * {@link IllegalArgumentException}，调用方 fail-closed 映射 400）。
     */
    public static FactorSpec toSpec(CustomFactorRecord record, FactorRegistry registry) {
        // lang 解析校验（store.py to_spec 前置语义）：非法值拒绝、python 定义
        // fail-closed（本仓未实现表达式级 Python 求值，静默按 DSL 编译会误拒）
        String lang = record.lang() == null ? FactorSpec.LANG_DSL
                : record.lang().strip().toLowerCase();
        if (!FactorSpec.LANG_DSL.equals(lang) && !FactorSpec.LANG_PYTHON.equals(lang)) {
            throw new IllegalArgumentException("未知 lang: " + lang + " (可选 dsl / python)");
        }
        if (FactorSpec.LANG_PYTHON.equals(lang)) {
            throw new IllegalArgumentException(
                    "lang=python 因子本仓暂不支持 (T2 表达式级 Python 未移植), 仅接受 dsl");
        }
        String label = record.label() == null ? "" : record.label().strip();
        if (label.isEmpty() || label.length() > 32) {
            throw new IllegalArgumentException("label 不能为空且不超过 32 字符");
        }
        if (!FactorLifecycle.isValidStatus(record.status())) {
            throw new IllegalArgumentException("status 必须是 " + FactorLifecycle.STATUSES + " 之一");
        }
        String registryId = registryId(record.userId(), record.factorId());
        String stability = FactorLifecycle.stabilityOf(record.status());
        String group = record.group() == null || record.group().isBlank()
                ? (record.isComposite() ? DEFAULT_COMPOSITE_GROUP : DEFAULT_CUSTOM_GROUP)
                : record.group();

        if (record.isComposite()) {
            Map<String, Double> members = requireValidMembers(record, registry, registryId);
            String expression = compositeExpression(members);
            CompiledFormula compiled = FactorDsl.compile(expression, registry);
            if (!compiled.ok()) {
                FactorDslError first = compiled.errors().get(0);
                throw new IllegalArgumentException("公式无效 [" + first.code() + "]: " + first.message());
            }
            return new FactorSpec(registryId, label, group, expression,
                    FactorSpec.Kind.COMPOSITE, record.version(), compiled.dependencies(),
                    compiled.warmupBars(), false, FactorSpec.PitSource.NONE,
                    FactorSpec.ALL_ASSETS, true, record.direction(), FactorSpec.UNIT_NONE,
                    stability, expression, FactorSpec.LANG_DSL,
                    compiled.inputWindows(), 1);
        }

        CompiledFormula compiled = FactorDsl.compile(record.formula(), registry);
        if (!compiled.ok()) {
            FactorDslError first = compiled.errors().get(0);
            throw new IllegalArgumentException("公式无效 [" + first.code() + "]: " + first.message());
        }
        Set<String> refs = new LinkedHashSet<>(compiled.referencedFactors());
        requireOwnRefs(refs, record.userId());
        requireNoReferenceCycle(registryId, refs, registry);
        return new FactorSpec(registryId, label, group, record.formula(),
                FactorSpec.Kind.CUSTOM, record.version(), compiled.dependencies(),
                compiled.warmupBars(), false, FactorSpec.PitSource.NONE,
                FactorSpec.ALL_ASSETS, true, record.direction(), FactorSpec.UNIT_NONE,
                stability, record.formula(), FactorSpec.LANG_DSL,
                compiled.inputWindows(), 1);
    }

    /**
     * composite 成员校验（store.py composite 分支逐条语义）：2~8 个、权重非零
     * 数字、不引用自身、成员 = 注册表因子（含本用户自定义/复合）或基准列。
     * 成员键 = 用户输入（用户面 slug 或运行期 id），归一化为运行期 id 返回——
     * 渲染表达式/持久化 members/引用扫描三者同源。
     */
    private static Map<String, Double> requireValidMembers(CustomFactorRecord record,
                                                           FactorRegistry registry,
                                                           String registryId) {
        Map<String, Double> members = record.members();
        if (members == null || members.size() < 2 || members.size() > MAX_COMPOSITE_MEMBERS) {
            throw new IllegalArgumentException("composite 成员必须是 2~" + MAX_COMPOSITE_MEMBERS + " 个");
        }
        Map<String, Double> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Double> e : members.entrySet()) {
            String memberId = e.getKey();
            if (memberId == null || memberId.isBlank()) {
                throw new IllegalArgumentException("成员因子 id 不能为空");
            }
            Double weight = e.getValue();
            if (weight == null || !Double.isFinite(weight) || weight == 0.0) {
                throw new IllegalArgumentException("成员 " + memberId + " 权重不能为 0");
            }
            String fullId = normalizeMemberId(memberId, record.userId());
            if (fullId.equals(registryId)) {
                throw new IllegalArgumentException("composite 不能引用自身");
            }
            normalized.put(fullId, weight);
        }
        requireOwnRefs(normalized.keySet(), record.userId());
        requireNoReferenceCycle(registryId, normalized.keySet(), registry);
        return normalized;
    }

    /**
     * 成员 id 归一化：用户面 slug（uf_/cf_ 模式）→ 本用户运行期 id（存在性交给
     * DSL 编译 E001 fail-closed）；其余（内置因子 id/基准列/完整运行期 id）原样。
     */
    private static String normalizeMemberId(String memberId, long userId) {
        boolean slugShaped = CUSTOM_ID_PATTERN.matcher(memberId).matches()
                || COMPOSITE_ID_PATTERN.matcher(memberId).matches();
        return slugShaped ? registryId(userId, memberId) : memberId;
    }

    /** 引用属主校验：{@code u{digits}_} 前缀引用必须属于本用户（跨用户越权拒绝）。 */
    private static void requireOwnRefs(Set<String> refs, long userId) {
        for (String ref : refs) {
            java.util.OptionalLong owner = ownUserIdOf(ref);
            if (owner.isPresent() && owner.getAsLong() != userId) {
                throw new IllegalArgumentException("未知成员因子: " + ref);
            }
        }
    }

    /**
     * 直接引用链环检测（见类注「循环引用」）：从新定义的运行期 id 出发沿注册表
     * 内 CUSTOM/COMPOSITE spec 的直接引用 DFS；回到起点即环。自引用在引用集
     * 含自身时先行拒绝。
     */
    private static void requireNoReferenceCycle(String selfRegistryId, Set<String> directRefs,
                                                FactorRegistry registry) {
        if (directRefs.contains(selfRegistryId)) {
            throw new IllegalArgumentException("factor 引用存在循环: " + selfRegistryId);
        }
        Set<String> visited = new LinkedHashSet<>();
        for (String ref : directRefs) {
            visit(selfRegistryId, ref, registry, visited);
        }
    }

    private static void visit(String selfRegistryId, String current, FactorRegistry registry,
                              Set<String> visited) {
        if (current.equals(selfRegistryId)) {
            throw new IllegalArgumentException("factor 引用存在循环: " + selfRegistryId);
        }
        if (!visited.add(current)) {
            return;
        }
        FactorSpec spec = registry.get(current);
        if (spec == null || (spec.kind() != FactorSpec.Kind.CUSTOM
                && spec.kind() != FactorSpec.Kind.COMPOSITE)
                || spec.expression() == null) {
            return;   // 基准列/内置 virtual 不引用自定义因子，链在此终止
        }
        CompiledFormula compiled = FactorDsl.compile(spec.expression(), registry,
                FactorInputs.PANEL_COLUMNS_SET);
        if (!compiled.ok()) {
            return;   // 已注册 spec 表达式理应可编译；不可编译按链终止（不误炸）
        }
        for (String ref : compiled.referencedFactors()) {
            visit(selfRegistryId, ref, registry, visited);
        }
    }

    // ------------------------------------------------------------- id 解析

    /**
     * 用户面 id 解析（api/factors.py _resolve_id/_slugify_id 语义）：显式 id 优先
     * （strip 后非空即用，模式校验交给 {@link #requireValidUserFacingId}）；缺省
     * 由 label slug 化（非 [a-z0-9_] → '_'，折叠下划线，≤44 字符）。slug 化后为空
     * 或退化为裸前缀（纯中文 label 等）<b>不再合成 {prefix}_f 放行</b>——原样返回，
     * 模式校验拒 400（TSP 同款「uf」→ pydantic pattern fail）。
     */
    public static String resolveId(String requested, String label, String prefix) {
        if (requested != null && !requested.strip().isEmpty()) {
            return requested.strip();
        }
        StringBuilder base = new StringBuilder();
        for (char ch : label.toLowerCase().toCharArray()) {
            base.append(ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '_' ? ch : '_');
        }
        String candidate = (prefix + "_" + base).replaceAll("^_+|_+$", "");
        candidate = candidate.length() > 44 ? candidate.substring(0, 44) : candidate;
        return candidate.replaceAll("_+", "_");
    }

    /** 用户面 id 模式校验（store.py to_spec id 分支；不合 → fail-closed）。 */
    public static void requireValidUserFacingId(String factorId, boolean composite) {
        Pattern pattern = composite ? COMPOSITE_ID_PATTERN : CUSTOM_ID_PATTERN;
        if (factorId == null || !pattern.matcher(factorId).matches()) {
            throw new IllegalArgumentException("id 必须匹配 " + pattern.pattern());
        }
    }
}
