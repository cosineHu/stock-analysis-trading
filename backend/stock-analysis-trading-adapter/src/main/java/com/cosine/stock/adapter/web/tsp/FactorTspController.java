package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.factor.FactorTrialExe;
import com.cosine.stock.domain.factor.FactorCoverage;
import com.cosine.stock.domain.factor.FactorDsl;
import com.cosine.stock.domain.factor.FactorInputs;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * TSP 兼容因子端点族（票 M4-05，ADR-0006 原生 JSON、无 COLA 包装；api-contract
 * §2.8 因子节）：GET /api/factors（目录列表 + 降级标注）、POST /api/factors/validate
 * （DSL 编译校验 → 结构化错误或 OK）、POST /api/factors/trial（小样本试算出 IC
 * 摘要）。custom/composite CRUD 九端点其余六端点归票 M4-06。响应形状 = TSP
 * api/factors.py 兼容 + 本仓降级标注增量键（available/missing_dependencies，
 * CONTEXT.md「降级点亮」：值恒 null、不补零、数据面到位即亮）。
 */
@RestController
@RequestMapping("/api/factors")
public class FactorTspController {

    private final FactorRegistry registry;
    private final FactorTrialExe trialExe;

    public FactorTspController(FactorRegistry registry, FactorTrialExe trialExe) {
        this.registry = registry;
        this.trialExe = trialExe;
    }

    // --------------------------------------------------------------- 目录

    /**
     * 因子目录（TSP list_factors 兼容形状；asset_type 过滤适用资产——财务 7 项
     * 仅股票，etf 过滤 = 70 项）。降级标注：{@code available=false} 附
     * {@code missing_dependencies}（缺失基准依赖列）。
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

        List<Map<String, Object>> factors = new ArrayList<>();
        for (FactorSpec spec : registry.all(assetType, false)) {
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
            item.put("warmup_bars", spec.warmupBars());
            item.put("pit", spec.pit());
            item.put("asset_types", new TreeSet<>(spec.assetTypes()));
            item.put("stability", spec.stability());
            item.put("scale_free", spec.scaleFree());
            item.put("dependencies", new TreeSet<>(spec.dependencies()));
            item.put("available", availability.available());
            item.put("missing_dependencies", new TreeSet<>(availability.missingDependencies()));
            factors.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("factors", factors);
        return ResponseEntity.ok(body);
    }

    // ------------------------------------------------------------ 公式校验

    /** 公式校验：语法/语义/窗口纪律/依赖推导，编译期 fail-closed（TSP 同形状）。 */
    @PostMapping("/validate")
    public ResponseEntity<Map<String, Object>> validate(@RequestBody Map<String, Object> request) {
        Object formula = request == null ? null : request.get("formula");
        ResponseEntity<Map<String, Object>> invalid = requireFormula(formula);
        if (invalid != null) {
            return invalid;
        }
        return ResponseEntity.ok(
                FactorDsl.compile(formula.toString(), registry).toPayload());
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
        FactorTrialExe.TrialOutcome outcome = trialExe.trial(formula.toString(), days);
        return ResponseEntity.status(outcome.status()).body(outcome.body());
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

    private static ResponseEntity<Map<String, Object>> badRequest(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", message);
        body.put("message", message);
        return ResponseEntity.badRequest().body(body);
    }
}
