package com.cosine.stock.adapter.web.tsp;

import com.cosine.stock.app.factor.CustomFactorExe;
import com.cosine.stock.app.factor.FactorBacktestExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.domain.factor.CustomFactorRecord;
import com.cosine.stock.domain.factor.CustomFactorSpecs;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * TSP 兼容因子检验端点族（票 M4-07，ADR-0006 原生 JSON；api-contract §2.8）：
 * GET /api/backtest/factor/columns、POST /factor/run、POST /factor/batch。
 * 响应形状 = TSP asdict(FactorResult)/asdict(FactorBatchResult)（含 metrics_v2
 * t_naive/t_newey_west/nw_lag/p_value/q_value）；业务失败（无数据等）以 200 +
 * error 字段返回（factor.py 同语义），参数非法 400 {detail}。
 *
 * <p>columns 含运行期注册的自定义/复合因子（本用户域——TSP 单用户全量的
 * per-user 收窄）；run/batch 的 factor_name 同集合（未知 id / 他用户自定义
 * 前缀均 400「不支持的因子」，属主校验不泄露存在性）。
 */
@RestController
@RequestMapping("/api/backtest/factor")
public class FactorBacktestTspController {

    /** 标的数上限（api/backtest.py FACTOR_MAX_SYMBOLS）。 */
    private static final int FACTOR_MAX_SYMBOLS = 1000;
    /** factor_names 上限（TSP 目录 77 + 自定义余量）。 */
    private static final int MAX_BATCH_FACTORS = 96;

    private final FactorBacktestExe exe;
    private final FactorRegistry registry;
    private final UserContextResolver users;
    private final CustomFactorExe customExe;

    public FactorBacktestTspController(FactorBacktestExe exe, FactorRegistry registry,
                                       UserContextResolver users, CustomFactorExe customExe) {
        this.exe = exe;
        this.registry = registry;
        this.users = users;
        this.customExe = customExe;
    }

    /**
     * 可研究因子列目录（factor_columns_view 形状：id/label/group/desc + archived——
     * TSP v0.3.35 起 columns 携带归档位，前端 selectableDefinitions 据此在选择器
     * 隐藏归档定义（已选中的保留可见，不破坏既有配置）。
     */
    @GetMapping("/columns")
    public Map<String, Object> columns() {
        long userId = users.currentUserId();
        Map<String, Boolean> archivedByFactorId = new LinkedHashMap<>();
        for (CustomFactorRecord record : customExe.list(userId)) {
            archivedByFactorId.put(record.factorId(), record.archived());
        }
        List<Map<String, Object>> columns = new ArrayList<>();
        for (FactorSpec spec : registry.all(null, false)) {
            Optional<String> ownFactorId =
                    CustomFactorSpecs.ownFactorId(spec.id(), userId);
            if (CustomFactorSpecs.ownUserIdOf(spec.id()).isPresent() && ownFactorId.isEmpty()) {
                continue;   // 他用户动态因子不出列目录
            }
            Map<String, Object> column = new LinkedHashMap<>();
            column.put("id", spec.id());
            column.put("label", spec.label());
            column.put("group", spec.group());
            column.put("desc", spec.formulaText());
            column.put("archived", ownFactorId
                    .map(archivedByFactorId::get).orElse(false));
            columns.add(column);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("columns", columns);
        return body;
    }

    /** 单因子检验（FactorResult 形状；业务失败 200 + error）。 */
    @PostMapping("/run")
    public Object run(@RequestBody Map<String, Object> body) {
        Object factorName = body.get("factor_name");
        if (!(factorName instanceof String name) || name.isBlank() || name.length() > 64) {
            return badRequest("factor_name 必须为 1~64 字符");
        }
        if (registry.get(name) == null || foreignCustomFactor(name, users.currentUserId())) {
            return badRequest("不支持的因子: " + name);
        }
        RequestParams params = RequestParams.parse(body);
        if (params.error != null) {
            return params.error;
        }
        return exe.run(name, params.symbols, params.start, params.end, params.startExplicitNull,
                params.nGroups, params.rebalance, params.weight, params.feesPct,
                params.slippageBps, params.assetType, params.commissionPct, params.stampTaxPct);
    }

    /** 批量检验（FactorBatchResult 形状；metrics_v2 字段）。 */
    @PostMapping("/batch")
    public Object batch(@RequestBody Map<String, Object> body) {
        Object rawNames = body.get("factor_names");
        if (!(rawNames instanceof List<?> rawList) || rawList.isEmpty()) {
            return badRequest("factor_names 必须为非空列表");
        }
        if (rawList.size() > MAX_BATCH_FACTORS) {
            return badRequest("factor_names 最多 " + MAX_BATCH_FACTORS + " 个");
        }
        List<String> factorNames = new ArrayList<>(new LinkedHashSet<>(
                rawList.stream().map(String::valueOf).toList()));   // 去重保序（dict.fromkeys）
        long userId = users.currentUserId();
        List<String> invalid = new ArrayList<>();
        for (String name : factorNames) {
            if (registry.get(name) == null || foreignCustomFactor(name, userId)) {
                invalid.add(name);
            }
        }
        if (!invalid.isEmpty()) {
            return badRequest("不支持的因子: " + String.join(", ", invalid));
        }
        RequestParams params = RequestParams.parse(body);
        if (params.error != null) {
            return params.error;
        }
        return exe.batch(factorNames, params.symbols, params.start, params.end,
                params.startExplicitNull, params.nGroups, params.rebalance, params.weight,
                params.feesPct, params.slippageBps, params.assetType,
                params.commissionPct, params.stampTaxPct);
    }

    /**
     * 他用户自定义/复合因子（{@code u{digits}_} 前缀属主非当前用户）→ 拒绝——与
     * columns 收窄同式回「不支持的因子」，不泄露他用户因子的存在性。
     */
    private static boolean foreignCustomFactor(String name, long userId) {
        OptionalLong owner = CustomFactorSpecs.ownUserIdOf(name);
        return owner.isPresent() && owner.getAsLong() != userId;
    }

    /** 请求参数（pydantic 界限的解析/校验面；error 非 null = 400 形状）。 */
    private record RequestParams(Set<String> symbols, LocalDate start, LocalDate end,
                                 boolean startExplicitNull, int nGroups, String rebalance,
                                 String weight, Double feesPct, Double slippageBps,
                                 String assetType, Double commissionPct, Double stampTaxPct,
                                 ResponseEntity<Map<String, Object>> error) {

        static RequestParams parse(Map<String, Object> body) {
            Set<String> symbols = null;
            Object rawSymbols = body.get("symbols");
            if (rawSymbols instanceof List<?> list) {
                symbols = new LinkedHashSet<>();
                for (Object s : list) {
                    symbols.add(String.valueOf(s));
                }
                if (symbols.size() > FACTOR_MAX_SYMBOLS) {
                    return fail("指定标的最多支持 " + FACTOR_MAX_SYMBOLS + " 只，请缩小标的范围。");
                }
            }
            boolean startExplicitNull = body.containsKey("start") && body.get("start") == null;
            LocalDate start = parseDate(body.get("start"));
            LocalDate end = parseDate(body.get("end"));
            if (body.get("start") != null && start == null) {
                return fail("start 必须为 ISO 日期 (yyyy-MM-dd)");
            }
            if (body.get("end") != null && end == null) {
                return fail("end 必须为 ISO 日期 (yyyy-MM-dd)");
            }
            int nGroups = intOf(body.get("n_groups"), 5);
            if (nGroups < 2 || nGroups > 10) {
                return fail("n_groups 必须在 [2,10] 内");
            }
            String rebalance = strOf(body.get("rebalance"), "monthly");
            if (!"daily".equals(rebalance) && !"weekly".equals(rebalance)
                    && !"monthly".equals(rebalance)) {
                return fail("rebalance 必须为 daily|weekly|monthly");
            }
            String weight = strOf(body.get("weight"), "equal");
            if (!"equal".equals(weight) && !"factor_weight".equals(weight)) {
                return fail("weight 必须为 equal|factor_weight");
            }
            String assetType = strOf(body.get("asset_type"), "stock");
            if (!"stock".equals(assetType) && !"etf".equals(assetType)) {
                return fail("asset_type 必须为 stock|etf");
            }
            Double feesPct = doubleOf(body.get("fees_pct"));
            Double slippageBps = doubleOf(body.get("slippage_bps"));
            Double commissionPct = doubleOf(body.get("commission_pct"));
            Double stampTaxPct = doubleOf(body.get("stamp_tax_pct"));
            return new RequestParams(symbols, start, end, startExplicitNull, nGroups, rebalance,
                    weight, feesPct, slippageBps, assetType, commissionPct, stampTaxPct, null);
        }

        private static RequestParams fail(String message) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("detail", message);
            body.put("message", message);
            return new RequestParams(null, null, null, false, 5, "monthly", "equal",
                    null, null, "stock", null, null,
                    ResponseEntity.badRequest().body(body));
        }

        private static LocalDate parseDate(Object value) {
            if (value == null || String.valueOf(value).isBlank()) {
                return null;
            }
            try {
                return LocalDate.parse(String.valueOf(value));
            } catch (RuntimeException e) {
                return null;
            }
        }

        private static int intOf(Object value, int fallback) {
            return value instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())
                    ? n.intValue() : fallback;
        }

        private static Double doubleOf(Object value) {
            return value instanceof Number n ? n.doubleValue() : null;
        }

        private static String strOf(Object value, String fallback) {
            return value == null ? fallback : String.valueOf(value);
        }
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("detail", message);
        body.put("message", message);
        return ResponseEntity.badRequest().body(body);
    }
}
