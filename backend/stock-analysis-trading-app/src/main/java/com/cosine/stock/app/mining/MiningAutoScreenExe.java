package com.cosine.stock.app.mining;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.factor.FactorBacktestExe;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.domain.backtest.NumericCompat;
import com.cosine.stock.domain.market.MarketSessions;

import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.factor.FactorSpec;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * L1 自动初筛（票 M4.5-05①；TSP {@code auto_mining.py} 的
 * {@code screen_all_factors}/{@code classify_factor}/{@code SCREEN_GATES} Java
 * 镜像，ADR-0007「Java 门房」纯 Java 面——不走 sidecar）。
 *
 * <p>四层漏斗定位：L1 本类只做「近期有信号」的先验过滤（注册表全量因子批量
 * 检验 → 置信档门槛筛达标池）；L2/L3/L4（相关性剪枝/束搜索/嵌套样本外验证）
 * 归 sidecar 内 vendored TSP 原码，本类不重复实现。达标判据与检验页服务端
 * 判读同源（|IC| / |IR| / |t_NW| / BH q）；q 缺失按通过处理（探索档小样本下
 * BH 校正保守）。
 *
 * <ul>
 *   <li><b>窗口</b>：近 {@value #SCREEN_WINDOW_DAYS} 自然日（与挖掘窗口解耦）；
 *       显式 start 只收紧不放宽（{@code screen_start = max(start, end-365d)}）；</li>
 *   <li><b>批量检验</b>：复用 {@link com.cosine.stock.app.factor.FactorBacktestExe#batch}
 *       （M4-07 metrics_v2：naive t / NW t / BH q），同面板逐因子评估、单因子
 *       失败不中止批次（item error 承载）；</li>
 *   <li><b>归因</b>：{@link #classifyFactor} 逐字对齐 TSP「类别 (细节)」格式；
 *       NaN/Inf 先清洗为 null 再比较（NaN 与任何比较均为 false，会绕过门槛
 *       误判达标）；</li>
 *   <li><b>池</b>：达标按 |IC|×|IR| 降序（截面信噪比口径）截断
 *       {@value #MAX_AUTO_POOL}（与 MiningStartRequest.factor_names 上限对齐）。</li>
 * </ul>
 *
 * <p>classify/排序截断为纯函数（public static，{@code MiningAutoScreenGateTest}
 * 无 Spring 直测——screen 依赖批量检验执行器，纯逻辑面独立保证可测性）。
 */
@Component
public class MiningAutoScreenExe {

    /** 挖掘请求因子池上限（TSP MAX_AUTO_POOL；MiningStartRequest.factor_names 同限）。 */
    public static final int MAX_AUTO_POOL = 48;

    /** L1 筛选窗口（自然日；auto_mining.py SCREEN_WINDOW_DAYS）。 */
    public static final int SCREEN_WINDOW_DAYS = 365;

    /**
     * SCREEN_GATES 三档门槛（auto_mining.py:50-54 逐值镜像）：
     * exploratory 0.02/0.15/1.5/0.20 · balanced 0.02/0.30/2.0/0.10 ·
     * strict 0.03/0.50/2.5/0.05。
     */
    public static final Map<String, ScreenGate> SCREEN_GATES = Map.of(
            "exploratory", new ScreenGate(0.02, 0.15, 1.5, 0.20),
            "balanced", new ScreenGate(0.02, 0.30, 2.0, 0.10),
            "strict", new ScreenGate(0.03, 0.50, 2.5, 0.05));

    private static final Set<String> ASSET_TYPES = Set.of("stock", "etf");

    private final FactorBacktestExe factorBacktest;
    private final FactorRegistry factors;
    private final MiningDataPlane dataPlane;

    public MiningAutoScreenExe(FactorBacktestExe factorBacktest,
                               FactorRegistry factors, MiningDataPlane dataPlane) {
        this.factorBacktest = factorBacktest;
        this.factors = factors;
        this.dataPlane = dataPlane;
    }

    // ─────────────────────────────────────────────── 编排（TSP screen_all_factors）

    /**
     * L1 全量筛选：注册表全部适用因子批量检验 → 达标池 + 失败原因分布。
     *
     * @param assetType 资产类型（stock/etf；本仓因子面以 stock 为主，etf 排除
     *                  财务等 stock-only 因子——registry 适用性过滤承载）
     * @param start     筛选窗起点（null = 仅近一年；显式值只收紧不放宽）
     * @param end       筛选窗终点（null = enriched 最新交易日，缺省 today——
     *                  TSP api 层同款缺省语义）
     * @param profile   预算档位（exploratory/balanced/strict → SCREEN_GATES）
     * @return TSP screen_all_factors 同形 Map（profile/gate/screen_window/
     *         n_total/n_qualified/pool/pool_truncated/qualified/failed/
     *         reason_counts/elapsed_ms）
     */
    public Map<String, Object> screen(String assetType, LocalDate start, LocalDate end,
                                      String profile) {
        ScreenGate gate = SCREEN_GATES.get(profile);
        if (gate == null) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "未知预算档位: " + MiningRunExe.safe(String.valueOf(profile)));
        }
        if (assetType == null || !ASSET_TYPES.contains(assetType)) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "asset_type 必须为 stock 或 etf: "
                            + MiningRunExe.safe(String.valueOf(assetType)));
        }
        LocalDate resolvedEnd = end != null ? end : resolveDefaultEnd();
        LocalDate screenStart = start != null && start.isAfter(resolvedEnd.minusDays(SCREEN_WINDOW_DAYS))
                ? start
                : resolvedEnd.minusDays(SCREEN_WINDOW_DAYS);

        // 因子清单 = 注册表全部适用因子（目录顺序；asset_type 适用性过滤，
        // TSP factor_columns_view 同款——本仓无跨资产因子面，顺序不得重排）
        List<FactorSpec> specs = factors.all(assetType, false);
        List<String> candidates = specs.stream().map(FactorSpec::id).toList();

        long began = System.nanoTime();
        // TSP FactorBatchConfig 缺省对齐：symbols=None/n_groups=5/rebalance="daily"
        // （auto 显式覆盖 monthly 缺省）/weight="equal"/commission/stamp_tax=null
        Map<String, Object> batch = factorBacktest.batch(candidates, null, screenStart,
                resolvedEnd, false, 5, "daily", "equal", null, null, assetType, null, null);
        double elapsedMs = NumericCompat.pyRound((System.nanoTime() - began) / 1_000_000.0, 1);

        // 批结果按 factor_name 索引（TSP by_name；缺结果项 → failed「未返回结果」）
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Object itemObj : listOf(batch.get("results"))) {
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) itemObj;
            byName.put(String.valueOf(item.get("factor_name")), item);
        }

        List<Map<String, Object>> qualified = new ArrayList<>();
        List<Map<String, Object>> failed = new ArrayList<>();
        for (String name : candidates) {
            Map<String, Object> item = byName.get(name);
            if (item == null) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("factor_name", name);
                row.put("label", name);
                row.put("group", "");
                row.put("ic", null);
                row.put("ir", null);
                row.put("t", null);
                row.put("q", null);
                row.put("reason", "未返回结果");
                failed.add(row);
                continue;
            }
            Double ic = finite(item.get("ic_mean"));
            Double ir = finite(item.get("ir"));
            Double t = finite(item.get("t_newey_west"));
            Double q = finite(item.get("q_value"));
            String reason = classifyFactor(stringValue(item.get("error")), ic, ir, t, q, gate);
            String label = stringValue(item.get("label"));
            String group = stringValue(item.get("group"));
            Map<String, Object> row = metricRow(name, label != null ? label : name,
                    group != null ? group : "", ic, ir, t, q);
            if (reason == null) {
                qualified.add(row);
            } else {
                row.put("reason", reason);
                failed.add(row);
            }
        }

        RankedPool ranked = rankPool(qualified, MAX_AUTO_POOL);

        // 失败原因分布：短类别（「 (」前半段）计数，按次数降序（稳定排序 = 首现序，
        // Python dict(sorted(..., key=-count)) 同语义）
        Map<String, Integer> reasonCounts = new LinkedHashMap<>();
        for (Map<String, Object> row : failed) {
            String category = shortReason(String.valueOf(row.get("reason")));
            reasonCounts.merge(category, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> counts = new ArrayList<>(reasonCounts.entrySet());
        counts.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
        Map<String, Integer> sortedCounts = new LinkedHashMap<>();
        counts.forEach(entry -> sortedCounts.put(entry.getKey(), entry.getValue()));

        Map<String, Object> gateDict = new LinkedHashMap<>();
        gateDict.put("min_abs_ic", gate.minAbsIc());
        gateDict.put("min_abs_ir", gate.minAbsIr());
        gateDict.put("min_abs_t", gate.minAbsT());
        gateDict.put("max_q", gate.maxQ());

        Map<String, Object> screenWindow = new LinkedHashMap<>();
        screenWindow.put("start", screenStart.toString());
        screenWindow.put("end", resolvedEnd.toString());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("profile", profile);
        out.put("gate", gateDict);
        out.put("screen_window", screenWindow);
        out.put("n_total", candidates.size());
        out.put("n_qualified", qualified.size());
        out.put("pool", ranked.pool());
        out.put("pool_truncated", ranked.truncated());
        out.put("qualified", qualified);
        out.put("failed", failed);
        out.put("reason_counts", sortedCounts);
        out.put("elapsed_ms", elapsedMs);
        return out;
    }

    // ─────────────────────────────────────────────── 纯逻辑面（可测性优先）

    /** 三档门槛（auto_mining.py ScreenGate frozen dataclass 镜像）。 */
    public record ScreenGate(double minAbsIc, double minAbsIr, double minAbsT, double maxQ) {
    }

    /** 池截断结果（pool = 达标因子名截断清单；truncated = 是否发生截断）。 */
    public record RankedPool(List<String> pool, boolean truncated) {
    }

    /**
     * 失败归因（TSP classify_factor 逐字镜像）：返回 null 表示达标；否则返回
     * 首个未过的门槛，格式统一为「类别 (细节)」。NaN/Inf 先清洗为 null 再比较
     * （NaN 与任何比较均为 false，会绕过门槛误判达标——清洗内置于本方法，
     * 调用方预清洗幂等）。
     */
    public static String classifyFactor(String error, Double ic, Double ir, Double t, Double q,
                                        ScreenGate gate) {
        if (error != null && !error.isBlank()) {
            return "计算失败 (" + truncate(error, 40) + ")";
        }
        ic = finite(ic);
        ir = finite(ir);
        t = finite(t);
        q = finite(q);
        if (ic == null || ir == null) {
            return "样本不足 (无有效 IC/IR)";
        }
        if (Math.abs(ic) < gate.minAbsIc()) {
            return "预测力弱 (|IC|<" + String.format("%.2f", gate.minAbsIc()) + ")";
        }
        if (Math.abs(ir) < gate.minAbsIr()) {
            return "稳定度低 (|IR|<" + String.format("%.2f", gate.minAbsIr()) + ")";
        }
        if (t == null) {
            return "样本不足 (无 NW t 值)";
        }
        if (Math.abs(t) < gate.minAbsT()) {
            return "不显著 (|t|<" + String.format("%.1f", gate.minAbsT()) + ")";
        }
        if (q != null && q > gate.maxQ()) {
            return "多重检验未过 (q>" + String.format("%.2f", gate.maxQ()) + ")";
        }
        return null;
    }

    /**
     * 池排序 + 截断：达标按 |IC|×|IR| 降序（null 记 0——TSP {@code or 0.0} 同款），
     * 截断到 maxFactors（List.sort 稳定排序 = 同分保持注册表目录序，TSP 同）。
     */
    public static RankedPool rankPool(List<Map<String, Object>> qualified, int maxFactors) {
        List<Map<String, Object>> sorted = new ArrayList<>(qualified);
        sorted.sort(Comparator.comparingDouble(
                (Map<String, Object> row) -> Math.abs(finite(row.get("ic")) == null
                        ? 0.0 : finite(row.get("ic")))
                        * Math.abs(finite(row.get("ir")) == null ? 0.0 : finite(row.get("ir")))
        ).reversed());
        List<String> pool = sorted.stream()
                .limit(maxFactors)
                .map(row -> String.valueOf(row.get("factor_name")))
                .toList();
        return new RankedPool(pool, sorted.size() > pool.size());
    }

    /** 失败原因归并到短类别（「类别 (细节)」的前半段；TSP _short_reason）。 */
    public static String shortReason(String reason) {
        int cut = reason.indexOf(" (");
        return (cut < 0 ? reason : reason.substring(0, cut)).trim();
    }

    // ─────────────────────────────────────────────── 小工具

    /** 达标/失败行（TSP _metric_row 同形：factor_name/label/group/ic/ir/t/q/direction）。 */
    private static Map<String, Object> metricRow(String name, String label, String group,
                                                 Double ic, Double ir, Double t, Double q) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("factor_name", name);
        row.put("label", label);
        row.put("group", group);
        row.put("ic", ic);
        row.put("ir", ir);
        row.put("t", t);
        row.put("q", q);
        // TSP: 1 if (ic_mean or 0) >= 0 else -1（null 记 0 → 正向）
        double icValue = ic == null ? 0.0 : ic;
        row.put("direction", icValue >= 0 ? 1 : -1);
        return row;
    }

    /** NaN/Inf 一律归 null（TSP _finite_or_none——防比较绕过 + 非法 JSON）。 */
    private static Double finite(Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        double d = number.doubleValue();
        return Double.isFinite(d) ? d : null;
    }

    private static String stringValue(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }

    private static String truncate(String raw, int max) {
        // 控制字符折叠（批次错误为引擎固定文案，可能内嵌因子 id——40 字符截断
        // 对齐 TSP str(error)[:40]；非请求回显面，不套 safe() 白名单以保留中文文案）
        String clean = raw.replaceAll("[\\p{Cntrl}]", " ");
        return clean.length() <= max ? clean : clean.substring(0, max);
    }

    private static List<Object> listOf(Object value) {
        return value instanceof List<?> list ? List.copyOf(list) : List.of();
    }

    /** end 缺省：enriched 最新交易日（信息性缺省；无效/无分区 → today）。 */
    private LocalDate resolveDefaultEnd() {
        String latest = dataPlane.latestEnrichedDate();
        try {
            // M60（M52 同款口径）：区间端点缺省北京时间今日（UTC 容器差一天）
            return latest == null || latest.isBlank()
                    ? MarketSessions.cnToday() : LocalDate.parse(latest);
        } catch (RuntimeException e) {
            return MarketSessions.cnToday();
        }
    }
}
