package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.factor.CustomFactorExe;
import com.cosine.stock.app.factor.FactorTrialExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.factor.CompiledFormula;
import com.cosine.stock.domain.factor.CustomFactorRecord;
import com.cosine.stock.domain.factor.CustomFactorSpecs;
import com.cosine.stock.domain.factor.FactorCoverage;
import com.cosine.stock.domain.factor.FactorDsl;
import com.cosine.stock.domain.factor.FactorInputs;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * TSP 兼容因子端点族（票 M4-05 + 票 M4-06，ADR-0006 原生 JSON、无 COLA 包装；
 * api-contract §2.8 因子节）：GET /api/factors（目录列表 + 降级标注 + 本用户
 * 自定义目录并入）、POST /api/factors/validate、POST /api/factors/trial（05）；
 * POST /custom、POST /composite、POST /custom/{id}/update、DELETE /custom/{id}
 * （?force=）、POST /custom/{id}/status、POST /custom/{id}/group（06）、
 * POST /custom/{id}/archive|unarchive（TSP v0.3.35 归档族回移）。
 * 响应形状 = TSP api/factors.py 兼容 + 本仓降级标注增量键。
 *
 * <p><b>user_id 隔离</b>：CRUD 全部以当前登录用户域执行（CustomFactorExe，
 * CustomFactorRepository 谓词携带 user_id）；目录列表并入<b>仅本用户</b>的自定义
 * 因子（运行期 id u{userId}_ 前缀过滤）——他用户因子不可见不可引用。
 */
@RestController
@RequestMapping("/api/factors")
public class FactorTspController {

    private final FactorRegistry registry;
    private final FactorTrialExe trialExe;
    private final CustomFactorExe customExe;
    private final UserContextResolver users;

    public FactorTspController(FactorRegistry registry, FactorTrialExe trialExe,
                               CustomFactorExe customExe, UserContextResolver users) {
        this.registry = registry;
        this.trialExe = trialExe;
        this.customExe = customExe;
        this.users = users;
    }

    // --------------------------------------------------------------- helpers

    /** 目录条目 status（上游 status_by_id 同语义）：本用户 custom/composite 行的生命周期，其余 null。 */
    private String lifecycleStatusOf(FactorSpec spec) {
        Optional<String> ownFactorId =
                CustomFactorSpecs.ownFactorId(spec.id(), users.currentUserId());
        if (ownFactorId.isEmpty()) {
            return null;
        }
        return customExe.list(users.currentUserId()).stream()
                .filter(r -> ownFactorId.get().equals(r.factorId()))
                .map(CustomFactorRecord::status)
                .findFirst().orElse(null);
    }

    /**
     * 目录条目归档位（TSP v0.3.35 回移）：本用户自定义/复合 → 盘上标记；
     * 其余（内置/他用户）→ false（上游 archived_by_id.get(id, False) 同语义——
     * 内置因子不在盘上定义，恒未归档）。
     */
    private boolean archivedOf(FactorSpec spec) {
        Optional<String> ownFactorId =
                CustomFactorSpecs.ownFactorId(spec.id(), users.currentUserId());
        if (ownFactorId.isEmpty()) {
            return false;
        }
        return customExe.list(users.currentUserId()).stream()
                .filter(r -> ownFactorId.get().equals(r.factorId()))
                .map(CustomFactorRecord::archived)
                .findFirst().orElse(false);
    }

    /**
     * lang 契约校验（FormulaValidateRequest lang pattern 对偶）：缺省 dsl；
     * 非 dsl|python → 400；python → 400 fail-closed（本仓未实现 Python 求值）。
     */
    private ResponseEntity<Map<String, Object>> rejectUnsupportedLang(Object lang) {
        String value = lang == null ? FactorSpec.LANG_DSL : lang.toString().strip().toLowerCase();
        if (!value.equals(FactorSpec.LANG_DSL) && !value.equals(FactorSpec.LANG_PYTHON)) {
            return badRequest("lang 必须为 dsl|python: " + value);
        }
        if (value.equals(FactorSpec.LANG_PYTHON)) {
            return badRequest("lang=python 公式本仓暂不支持 (T2 表达式级 Python 未移植), 仅接受 dsl");
        }
        return null;
    }

    // --------------------------------------------------------------- 目录

    /**
     * 因子目录（TSP list_factors 兼容形状；asset_type 过滤适用资产——财务 7 项
     * 仅股票，etf 过滤 = 70 项 + 自定义面）。降级标注：{@code available=false} 附
     * {@code missing_dependencies}。票06：内置目录后并入本用户 custom/composite
     * 因子（注册表动态位，运行期 id 暴露——DSL 引用即用该 id）。
     */
    @GetMapping
    public ResponseEntity<Map<String, Object>> factors(
            @RequestParam(name = "asset_type", required = false) String assetType) {
        if (assetType != null && !assetType.equals("stock") && !assetType.equals("etf")) {
            return badRequest("asset_type 必须为 stock|etf");
        }
        FactorCoverage coverage = FactorCoverage.of(registry, FactorInputs.AVAILABLE_COLUMNS);
        Map<String, FactorCoverage.Availability> byId = new LinkedHashMap<>();
        coverage.entries().forEach(e -> byId.put(e.spec().id(), e));

        long userId = users.currentUserId();
        List<Map<String, Object>> factors = new ArrayList<>();
        for (FactorSpec spec : registry.all(assetType, false)) {
            boolean ownCustom = CustomFactorSpecs.ownFactorId(spec.id(), userId).isPresent();
            if (CustomFactorSpecs.ownUserIdOf(spec.id()).isPresent() && !ownCustom) {
                continue;   // 他用户动态因子不出目录（内置目录 id 无 u{digits}_ 前缀不受影响）
            }
            FactorCoverage.Availability availability = byId.get(spec.id());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", spec.id());
            item.put("label", spec.label());
            item.put("group", spec.group());
            item.put("kind", spec.kind().name().toLowerCase());
            item.put("version", spec.version());
            item.put("formula", spec.formulaText());
            item.put("direction", spec.direction());
            item.put("unit", spec.unit());
            // 预热 = 沿依赖链累计（registry.py factor_warmup_bars 对偶）：
            // spec.warmupBars() 只是声明值，ma20_bias 会报 1（前端「无预热」错显）。
            item.put("warmup_bars", registry.warmupBarsOf(spec.id()));
            item.put("pit", spec.pit());
            item.put("asset_types", new TreeSet<>(spec.assetTypes()));
            item.put("stability", spec.stability());
            item.put("scale_free", spec.scaleFree());
            item.put("dependencies", new TreeSet<>(spec.dependencies()));
            item.put("available", availability == null || availability.available());
            item.put("missing_dependencies", availability == null ? Set.of()
                    : new TreeSet<>(availability.missingDependencies()));
            item.put("lang", spec.lang());
            // status 下发（上游 api/factors.py list_factors status_by_id 同语义）：
            // 本用户自定义/复合因子取生命周期 status，其余（内置/他用户）→ null
            item.put("status", lifecycleStatusOf(spec));
            item.put("archived", archivedOf(spec));
            factors.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("factors", factors);
        return ResponseEntity.ok(body);
    }

    // ------------------------------------------------------------ 公式校验

    /**
     * 公式校验：语法/语义/窗口纪律/依赖推导，编译期 fail-closed（TSP 同形状）。
     * lang 契约（FormulaValidateRequest lang pattern 对偶）：缺省 dsl，
     * 非 dsl|python → 400，python → 400（本仓未实现 Python 求值，fail-closed）。
     */
    @PostMapping("/validate")
    public ResponseEntity<Map<String, Object>> validate(@RequestBody Map<String, Object> request) {
        Object formula = request == null ? null : request.get("formula");
        ResponseEntity<Map<String, Object>> invalid = requireFormula(formula);
        if (invalid != null) {
            return invalid;
        }
        ResponseEntity<Map<String, Object>> langError = rejectUnsupportedLang(
                request.get("lang"));
        if (langError != null) {
            return langError;
        }
        CompiledFormula compiled = FactorDsl.compile(formula.toString(), registry);
        ResponseEntity<Map<String, Object>> foreign = rejectForeignRefs(compiled);
        if (foreign != null) {
            return foreign;
        }
        return ResponseEntity.ok(compiled.toPayload());
    }

    // ------------------------------------------------------------ 公式试算

    /**
     * 公式试算：最近窗口截面 Rank IC 快照（body: formula / asset_type? / days?；
     * days ∈ [20,120] 默认 40，TSP 同界）。编译失败/数据缺席 → 400 结构化错误。
     */
    @PostMapping("/trial")
    public ResponseEntity<Map<String, Object>> trial(@RequestBody Map<String, Object> request) {
        Object formula = request == null ? null : request.get("formula");
        ResponseEntity<Map<String, Object>> invalid = requireFormula(formula);
        if (invalid != null) {
            return invalid;
        }
        ResponseEntity<Map<String, Object>> langError = rejectUnsupportedLang(
                request == null ? null : request.get("lang"));
        if (langError != null) {
            return langError;
        }
        Object assetType = request.getOrDefault("asset_type", "stock");
        if (!"stock".equals(assetType) && !"etf".equals(assetType)) {
            return badRequest("asset_type 必须为 stock|etf");
        }
        Object daysRaw = request.getOrDefault("days", 40);
        if (daysRaw == null) {
            return badRequest("days 必须为整数");
        }
        int days;
        if (daysRaw instanceof Number n) {
            // 拒小数静默截断（40.7 → 40 的隐式变口径；TSP pydantic int 同拒）
            if (n.doubleValue() != Math.rint(n.doubleValue())) {
                return badRequest("days 必须为整数");
            }
            days = n.intValue();
        } else {
            try {
                days = Integer.parseInt(String.valueOf(daysRaw));
            } catch (NumberFormatException e) {
                return badRequest("days 必须为整数");
            }
        }
        if (days < 20 || days > 120) {
            return badRequest("days 必须在 [20,120] 内");
        }
        FactorTrialExe.TrialOutcome outcome =
                trialExe.trial(users.currentUserId(), formula.toString(), days,
                        String.valueOf(assetType));
        return ResponseEntity.status(outcome.status()).body(outcome.body());
    }

    // ---------------------------------------------- 自定义/复合因子 CRUD（06）

    /** 保存自定义公式因子：编译通过 + id 模式 + 引用链无环（fail-closed）。 */
    @PostMapping("/custom")
    public ResponseEntity<Map<String, Object>> createCustom(@RequestBody Map<String, Object> request) {
        return create(request, false);
    }

    /** 保存复合因子：成员校验 + 循环引用检查（值由成员物化路径计算，无需试算）。 */
    @PostMapping("/composite")
    public ResponseEntity<Map<String, Object>> createComposite(@RequestBody Map<String, Object> request) {
        return create(request, true);
    }

    /** 编辑已有自定义因子：与创建同一门禁；公式变化状态回 draft（版本提升注册）。 */
    @PostMapping("/custom/{factorId}/update")
    public ResponseEntity<Map<String, Object>> updateCustom(@PathVariable String factorId,
                                                            @RequestBody Map<String, Object> request) {
        ResponseEntity<Map<String, Object>> invalid = validateCustomBody(request, false);
        if (invalid != null) {
            return invalid;
        }
        try {
            CustomFactorRecord record = customExe.update(users.currentUserId(), factorId,
                    str(request.get("label")), groupOf(request), str(request.get("formula")),
                    str(request.getOrDefault("description", "")),
                    directionOf(request));
            return ResponseEntity.ok(savedPayload(record.factorId(), record.version(),
                    record.status()));
        } catch (CustomFactorExe.CustomFactorException e) {
            return error(e.status(), e.getMessage());
        } catch (RuntimeException e) {
            return error(400, String.valueOf(e.getMessage()));
        }
    }

    /** 删除自定义/复合因子：引用检查 fail-closed（?force=true 越过）。 */
    @DeleteMapping("/custom/{factorId}")
    public ResponseEntity<Map<String, Object>> deleteCustom(@PathVariable String factorId,
                                                            @RequestParam(name = "force",
                                                                    required = false) String force) {
        boolean forceDelete = "true".equalsIgnoreCase(force) || "1".equals(force);
        try {
            CustomFactorExe.DeleteResult result =
                    customExe.delete(users.currentUserId(), factorId, forceDelete);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("id", factorId);
            body.put("removed_references", result.references());
            return ResponseEntity.ok(body);
        } catch (CustomFactorExe.CustomFactorException e) {
            if (e.status() == 409) {
                // TSP 409 形状：detail = {message, references} 对象（api/factors.py 同构）
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("message", e.getMessage());
                detail.put("references", e.references());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("detail", detail);
                return ResponseEntity.status(409).body(body);
            }
            return error(e.status(), e.getMessage());
        }
    }

    /** 生命周期状态迁移（draft→active→watch→retired 合法迁移矩阵，fail-closed）。 */
    @PostMapping("/custom/{factorId}/status")
    public ResponseEntity<Map<String, Object>> updateStatus(@PathVariable String factorId,
                                                            @RequestBody Map<String, Object> request) {
        Object status = request == null ? null : request.get("status");
        try {
            CustomFactorRecord record = customExe.updateStatus(users.currentUserId(), factorId,
                    status == null ? null : status.toString());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("id", record.factorId());
            body.put("status", record.status());
            return ResponseEntity.ok(body);
        } catch (CustomFactorExe.CustomFactorException e) {
            return error(e.status(), e.getMessage());
        }
    }

    /** 分组变更（内置因子分组与快照/预设绑定不可改；自定义/复合可改）。 */
    @PostMapping("/custom/{factorId}/group")
    public ResponseEntity<Map<String, Object>> updateGroup(@PathVariable String factorId,
                                                           @RequestBody Map<String, Object> request) {
        Object group = request == null ? null : request.get("group");
        try {
            CustomFactorRecord record = customExe.updateGroup(users.currentUserId(), factorId,
                    group == null ? null : group.toString());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("id", record.factorId());
            body.put("group", record.group());
            return ResponseEntity.ok(body);
        } catch (CustomFactorExe.CustomFactorException e) {
            return error(e.status(), e.getMessage());
        }
    }

    /**
     * 归档/恢复（TSP v0.3.35 {@code /custom/{id}/archive|unarchive} 对偶）：
     * 可逆标记，不移除定义文件、不注销注册表——已引用该因子的策略照常计算，
     * 归档只影响因子库/选择器可见性。响应 {@code {ok, id, archived}}。
     */
    @PostMapping("/custom/{factorId}/archive")
    public ResponseEntity<Map<String, Object>> archive(@PathVariable String factorId) {
        return setArchived(factorId, true);
    }

    @PostMapping("/custom/{factorId}/unarchive")
    public ResponseEntity<Map<String, Object>> unarchive(@PathVariable String factorId) {
        return setArchived(factorId, false);
    }

    private ResponseEntity<Map<String, Object>> setArchived(String factorId, boolean archived) {
        try {
            CustomFactorRecord record =
                    customExe.setArchived(users.currentUserId(), factorId, archived);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("id", record.factorId());
            body.put("archived", record.archived());
            return ResponseEntity.ok(body);
        } catch (CustomFactorExe.CustomFactorException e) {
            return error(e.status(), e.getMessage());
        }
    }

    // ── 内部 ─────────────────────────────────────────────────────────────

    /** custom/composite 创建公共路径（TSP create_custom_factor/create_composite_factor）。 */
    private ResponseEntity<Map<String, Object>> create(Map<String, Object> request,
                                                       boolean composite) {
        ResponseEntity<Map<String, Object>> invalid =
                validateCustomBody(request, composite);
        if (invalid != null) {
            return invalid;
        }
        try {
            CustomFactorRecord record = customExe.create(users.currentUserId(), composite,
                    str(request.get("id")), str(request.get("label")), groupOf(request),
                    composite ? null : str(request.get("formula")),
                    composite ? membersOf(request) : null,
                    str(request.getOrDefault("description", "")),
                    directionOf(request));
            return ResponseEntity.ok(savedPayload(record.factorId(), record.version(), null));
        } catch (CustomFactorExe.CustomFactorException e) {
            return error(e.status(), e.getMessage());
        } catch (RuntimeException e) {
            return error(400, String.valueOf(e.getMessage()));
        }
    }

    /** {ok, id, version[, status]} 响应形状。 */
    private static Map<String, Object> savedPayload(String factorId, int version, String status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("id", factorId);
        body.put("version", version);
        if (status != null) {
            body.put("status", status);
        }
        return body;
    }

    /** 创建/编辑基础校验（TSP pydantic 界限：label 1..32、formula 1..2000、group 0..16、
     *  description 0..500、方向枚举——超长 400，不撞 DB 列宽）。 */
    private static ResponseEntity<Map<String, Object>> validateCustomBody(
            Map<String, Object> request, boolean composite) {
        if (request == null) {
            return badRequest("请求体不能为空");
        }
        String label = str(request.get("label"));
        if (label == null || label.isBlank()) {
            return badRequest("label 不能为空");
        }
        if (label.length() > 32) {
            return badRequest("label 长度超限: > 32");
        }
        if (!composite) {
            String formula = str(request.get("formula"));
            if (formula == null || formula.isBlank()) {
                return badRequest("formula 不能为空");
            }
            if (formula.length() > 2000) {
                return badRequest("formula 长度超限: > 2000");
            }
        } else if (!(request.get("members") instanceof Map<?, ?> members)
                || members.size() < 2 || members.size() > CustomFactorSpecs.MAX_COMPOSITE_MEMBERS) {
            return badRequest("members 必须是 2~" + CustomFactorSpecs.MAX_COMPOSITE_MEMBERS + " 个");
        }
        String group = groupOf(request);
        if (group != null && group.length() > 16) {
            return badRequest("group 长度超限: > 16");
        }
        String description = str(request.get("description"));
        if (description != null && description.length() > 500) {
            return badRequest("description 长度超限: > 500");
        }
        String direction = directionOf(request);
        if (!"high".equals(direction) && !"low".equals(direction) && !"none".equals(direction)) {
            return badRequest("direction 必须为 high|low|none");
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Double> membersOf(Map<String, Object> request) {
        Object raw = request.get("members");
        if (!(raw instanceof Map<?, ?> rawMap)) {
            return Map.of();
        }
        Map<String, Double> members = new LinkedHashMap<>();   // 保插入序（TSP dict 同序）
        for (Map.Entry<?, ?> e : rawMap.entrySet()) {
            Double weight;
            if (e.getValue() instanceof Number n) {
                weight = n.doubleValue();
            } else {
                try {
                    weight = Double.parseDouble(String.valueOf(e.getValue()));
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException(
                            "成员 " + e.getKey() + " 权重必须是数字");
                }
            }
            members.put(String.valueOf(e.getKey()), weight);
        }
        return members;
    }

    private static String groupOf(Map<String, Object> request) {
        Object group = request.get("group");
        return group == null || String.valueOf(group).isBlank()
                ? null : String.valueOf(group);
    }

    private static String directionOf(Map<String, Object> request) {
        Object direction = request.get("direction");
        return direction == null ? "none" : String.valueOf(direction);
    }

    /** 公式基础校验（TSP pydantic min_length=1/max_length=2000 → 400 同语义）。 */
    private static ResponseEntity<Map<String, Object>> requireFormula(Object formula) {
        if (formula == null || formula.toString().isBlank()) {
            return badRequest("formula 不能为空");
        }
        if (formula.toString().length() > 2000) {
            return badRequest("formula 长度超限: > 2000");
        }
        return null;
    }

    /**
     * 他用户自定义因子引用拒止（编译通过后对引用面逐个属主校验——注册表共享下
     * {@code u{digits}_} 前缀 id 编译可过，fail-closed 回「不支持的因子」不泄露
     * 存在性；内置因子与热列/面板列等非注册因子不在检查面）。编译失败不在此拦，
     * 结构化错误面照常返回。
     */
    private ResponseEntity<Map<String, Object>> rejectForeignRefs(CompiledFormula compiled) {
        if (!compiled.ok()) {
            return null;
        }
        long userId = users.currentUserId();
        for (String ref : compiled.referencedFactors()) {
            OptionalLong owner = CustomFactorSpecs.ownUserIdOf(ref);
            if (owner.isPresent() && owner.getAsLong() != userId) {
                return badRequest("不支持的因子: " + ref);
            }
        }
        return null;
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", message);
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String message) {
        return error(400, message);
    }
}
