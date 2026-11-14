package com.cosine.stock.app.mining;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.domain.factor.FactorRegistry;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * 挖掘 run 提交编排（票 M4.5-03；COLA executor 惯例，BacktestJobExe 同位）——
 * 票04 控制器与本票编排测试共用的唯一提交入口：
 *
 * <ol>
 *   <li>提交面校验（fail-closed 400；引用完整性——未知因子/策略 id——归 worker
 *       侧 run_mining_runtime 强校验，run 以 failed 终态如实回显，不在 Java 重抄
 *       TSP 校验面）；</li>
 *   <li>signature = 请求指纹（键序归一 JSON 的 SHA-256 hex——<b>裁量偏差</b>：
 *       V20 注释写 blake2b，JDK 无 BLAKE2 且该指纹仅 Java 侧去重消费、不与 TSP
 *       互校，SHA-256 64 hex 同宽同域）；</li>
 *   <li>签名去重归口：{@code findActiveBySignature} 命中未终态 run → 400
 *       {@link MiningErrors#SIGNATURE_ACTIVE}（force=true 绕行重跑）；</li>
 *   <li>配额闸（日配额/单用户并发 1，429）→ <b>自定义因子导出（票06①）</b>：
 *       active uf_/cf_ 含引用链导出 sidecar store + factor_names 运行期 id 归一
 *       （失败 fail-closed——先于 PG register，无半配置 run）→ PG 索引 insert
 *       queued（双写）→ launcher 异步编排（全局 Semaphore(1) 在 launcher 内排队）。</li>
 * </ol>
 */
@Component
public class MiningRunExe {

    static final ObjectMapper JSON = new ObjectMapper();

    /** 预算档位（TSP _PROFILE_NAMES）。 */
    private static final Set<String> BUDGET_PROFILES = Set.of("exploratory", "balanced", "strict");
    /** 资产类型（TSP mining runtime 校验域）。 */
    private static final Set<String> ASSET_TYPES = Set.of("stock", "etf");
    /** 发起来源（V20 source 列契约枚举）。 */
    private static final Set<String> SOURCES = Set.of("manual", "auto", "scheduled");
    /** 因子清单上限（TSP：mining supports at most 48 factors）。 */
    private static final int MAX_FACTORS = 48;
    /** TSP MAX_COMBINATION_SIZE / MAX_BEAM_WIDTH / MAX_FINALISTS（上限对齐）。 */
    private static final int MAX_COMBINATION_SIZE = 4;
    private static final int MAX_BEAM_WIDTH = 32;
    private static final int MAX_FINALISTS = 8;
    /** TSP MiningStartRequest 数值键默认（无默认值键的引用面——worker 侧同源兜底）。 */
    private static final double DEFAULT_COMMISSION_PCT = 0.0002;
    private static final double DEFAULT_STAMP_TAX_PCT = 0.0005;
    private static final double DEFAULT_SLIPPAGE_BPS = 5.0;
    private static final double DEFAULT_CORRELATION_THRESHOLD = 0.75;
    private static final int DEFAULT_MAX_COMBINATION_FACTORS = 4;
    private static final int DEFAULT_BEAM_WIDTH = 12;
    private static final int DEFAULT_MAX_FINALISTS = 8;

    private final MiningRunRegistry registry;
    private final MiningSidecarLauncher launcher;
    private final MiningQuotaService quota;
    private final MiningDataPlane dataPlane;
    private final FactorRegistry factors;
    private final StrategyRegistry strategies;
    private final MiningCustomFactorExporter customFactors;
    private final MiningAvailabilityExe availability;

    public MiningRunExe(MiningRunRegistry registry, MiningSidecarLauncher launcher,
                        MiningQuotaService quota, MiningDataPlane dataPlane,
                        FactorRegistry factors, StrategyRegistry strategies,
                        MiningCustomFactorExporter customFactors,
                        MiningAvailabilityExe availability) {
        this.registry = registry;
        this.launcher = launcher;
        this.quota = quota;
        this.dataPlane = dataPlane;
        this.factors = factors;
        this.strategies = strategies;
        this.customFactors = customFactors;
        this.availability = availability;
    }

    /**
     * 发起挖掘 run：校验 → 去重 → 配额 → PG 注册（queued）→ 异步编排。
     *
     * @param request 请求字段（MiningStartRequest 形状的 Map 面；require_regime
     *                由 launcher 固定覆写 false，不接收调用方值）
     * @param force   true 绕过签名去重（同参重跑）
     * @return 服务端生成的 run_id（32 位 hex）
     */
    public String submit(long userId, Map<String, Object> request, String source, boolean force) {
        Map<String, Object> clean = validated(request, source);
        String signature = signature(clean);
        if (!force) {
            registry.findActiveBySignature(userId, signature).ifPresent(row -> {
                throw new BizException(MiningErrors.SIGNATURE_ACTIVE,
                        "同参数挖掘任务进行中（runId=" + row.runId() + "），等待完成或 force 重跑");
            });
        }
        MiningQuotaService.ReleaseHandle handle = quota.acquire(userId);
        String runId = UUID.randomUUID().toString().replace("-", "");
        try {
            customFactors.exportActive(userId, clean);   // 票06①：active 自定义/复合因子导出 + factor_names 归一（fail-closed）
            Path cancelFile = dataPlane.dataDir().resolve(runId + ".cancel");
            MiningRunRegistry.MiningRun run = registry.register(userId, runId, source,
                    signature, writeJson(clean), cancelFile);
            launcher.launch(run, clean, handle);
            return runId;
        } catch (RuntimeException | Error e) {
            handle.release();   // 注册失败回吐配额占位（BacktestJobExe 审查 B1 同款）
            throw e;
        }
    }

    /**
     * 取消（归口 registry）：run 不存在/他属/已终态 → false（票04 归口 404/409
     * 面，此处不泄露存在性）；queued/running/cancelling → 写取消信号文件返回 true。
     */
    public boolean cancel(long userId, String runId) {
        return registry.cancel(userId, runId);
    }

    /** 配额面板。 */
    public Map<String, Object> quotaSnapshot(long userId) {
        return quota.snapshot(userId);
    }

    // ─────────────────────────────────────────────── 校验 / 指纹

    /** 提交面校验 + 规整（缺省填充；保持字段原样透传给 worker）。 */
    private Map<String, Object> validated(Map<String, Object> request, String source) {
        if (request == null || request.isEmpty()) {
            throw new BizException(MiningErrors.PARAM_INVALID, "挖掘请求不能为空");
        }
        if (!SOURCES.contains(source)) {
            throw new BizException(MiningErrors.PARAM_INVALID, "未知发起来源: " + source);
        }
        Map<String, Object> clean = new LinkedHashMap<>(request);
        clean.putIfAbsent("asset_type", "stock");
        clean.putIfAbsent("budget_profile", "balanced");
        if (!ASSET_TYPES.contains(String.valueOf(clean.get("asset_type")))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "asset_type 必须为 stock 或 etf: " + safe(String.valueOf(clean.get("asset_type"))));
        }
        if (!BUDGET_PROFILES.contains(String.valueOf(clean.get("budget_profile")))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "未知预算档位: " + safe(String.valueOf(clean.get("budget_profile"))));
        }
        // factor_names ⊂ 注册表（TSP MiningStartRequest._known_factors 同款；未知
        // 因子 → 400 立即反馈，不在 Java 重抄 TSP 校验面其余部分）
        Object rawFactors = clean.get("factor_names");
        if (!(rawFactors instanceof List<?> names) || names.isEmpty()
                || names.stream().anyMatch(name -> String.valueOf(name).isBlank())) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor_names 必须为非空字符串清单");
        }
        for (Object name : names) {
            String id = String.valueOf(name);
            if (id.length() > 120) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "factor_names 项必须为 1..120 字符: " + safe(id));
            }
            if (factors.get(id) == null) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "未知因子: " + safe(id) + "（因子注册表不存在或尚未物化）");
            }
        }
        if (names.size() > MAX_FACTORS) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor_names 最多 " + MAX_FACTORS + " 个: " + names.size());
        }
        if (names.stream().distinct().count() != names.size()) {
            throw new BizException(MiningErrors.PARAM_INVALID, "factor_names 必须唯一");
        }
        // strategy_ids ⊂ 策略注册表（存在性；research_only/matrix-native 等深校验
        // 归 worker run_mining_runtime——Java 无策略 meta 数据面）。空/缺失合法
        //（TSP default_factory=list——auto 初筛链传空清单）
        Object rawStrategies = clean.get("strategy_ids");
        if (rawStrategies instanceof List<?> ids && !ids.isEmpty()) {
            for (Object id : ids) {
                String strategyId = String.valueOf(id);
                if (strategyId.length() > 120) {
                    throw new BizException(MiningErrors.PARAM_INVALID,
                            "strategy_ids 项必须为 1..120 字符: " + safe(strategyId));
                }
                if (strategies.find(strategyId).isEmpty()) {
                    throw new BizException(MiningErrors.PARAM_INVALID,
                            "未知策略: " + safe(strategyId) + "（策略注册表不存在）");
                }
            }
            if (ids.size() > 8) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "strategy_ids 最多 8 个: " + ids.size());
            }
        }
        // symbols（可选：缺省 None = 全市场）：去重 ≤ 10000（TSP _symbols 同款）
        Object symbols = clean.get("symbols");
        if (symbols instanceof List<?> symbolList) {
            List<String> cleaned = symbolList.stream()
                    .filter(value -> !String.valueOf(value).isBlank())
                    .map(String::valueOf).toList();
            if (cleaned.size() > 10_000) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "symbols 超过 10000 个: " + cleaned.size());
            }
            if (cleaned.stream().distinct().count() != cleaned.size()) {
                throw new BizException(MiningErrors.PARAM_INVALID, "symbols 必须唯一");
            }
            clean.put("symbols", cleaned);
        }
        // 日期（可选；ISO YYYY-MM-DD + start≤end）
        LocalDate start = optDate(clean.get("start"), "start");
        LocalDate end = optDate(clean.get("end"), "end");
        if (start != null && end != null && start.isAfter(end)) {
            throw new BizException(MiningErrors.PARAM_INVALID, "start 必须不晚于 end");
        }
        // 数据面预检（TSP require_mining_availability 前置同款）：bar 不足请求级
        // 400 拒绝，不创建注定失败的 run（手动/auto/定时三路 submit 同归口）
        availability.requireEligible(String.valueOf(clean.get("asset_type")),
                String.valueOf(clean.get("budget_profile")), start, end);
        // 数值键（TSP 范围，缺省填充后校验；worker 侧同源兜底）
        double commission = optDouble(clean, "commission_pct", DEFAULT_COMMISSION_PCT);
        checkRange("commission_pct", commission, 0.0, 0.05);
        clean.put("commission_pct", commission);
        double stampTax = optDouble(clean, "stamp_tax_pct", DEFAULT_STAMP_TAX_PCT);
        checkRange("stamp_tax_pct", stampTax, 0.0, 0.05);
        clean.put("stamp_tax_pct", stampTax);
        double slippage = optDouble(clean, "slippage_bps", DEFAULT_SLIPPAGE_BPS);
        checkRange("slippage_bps", slippage, 0.0, 1000.0);
        clean.put("slippage_bps", slippage);
        double correlation = optDouble(clean, "correlation_threshold", DEFAULT_CORRELATION_THRESHOLD);
        checkRange("correlation_threshold", correlation, 0.0, 1.0);
        clean.put("correlation_threshold", correlation);
        int maxCombination = optInt(clean, "max_combination_factors", DEFAULT_MAX_COMBINATION_FACTORS);
        checkRange("max_combination_factors", maxCombination, 1, MAX_COMBINATION_SIZE);
        clean.put("max_combination_factors", maxCombination);
        int beam = optInt(clean, "beam_width", DEFAULT_BEAM_WIDTH);
        checkRange("beam_width", beam, 1, MAX_BEAM_WIDTH);
        clean.put("beam_width", beam);
        int finalists = optInt(clean, "max_finalists", DEFAULT_MAX_FINALISTS);
        checkRange("max_finalists", finalists, 1, MAX_FINALISTS);
        clean.put("max_finalists", finalists);
        // 本仓扩展键（测试桩/对拍面）：forward_horizon 1/3/5
        Object horizon = clean.get("forward_horizon");
        if (horizon != null
                && JSON.valueToTree(horizon).asInt(-1) != 1
                && JSON.valueToTree(horizon).asInt(-1) != 3
                && JSON.valueToTree(horizon).asInt(-1) != 5) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "forward_horizon 必须为 1/3/5: " + safe(String.valueOf(horizon)));
        }
        return clean;
    }

    private static LocalDate optDate(Object value, String key) {
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(String.valueOf(value));
        } catch (DateTimeParseException e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    key + " 必须为 ISO YYYY-MM-DD 格式: " + value);
        }
    }

    private static double optDouble(Map<String, Object> request, String key, double fallback) {
        Object value = request.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    key + " 必须为数字: " + safe(String.valueOf(value)));
        }
    }

    private static int optInt(Map<String, Object> request, String key, int fallback) {
        Object value = request.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    key + " 必须为整数: " + safe(String.valueOf(value)));
        }
    }

    private static void checkRange(String key, double value, double min, double max) {
        if (value < min || value > max) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    key + " 必须在 " + min + ".." + max + " 内: " + safe(String.valueOf(value)));
        }
    }

    private static void checkRange(String key, int value, int min, int max) {
        if (value < min || value > max) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    key + " 必须在 " + min + ".." + max + " 内: " + safe(String.valueOf(value)));
        }
    }

    /** 错误回显净化（票03 口径；架构评审候选 1 归一——单点 SafeEcho.sanitize）。 */
    public static String safe(String raw) {
        return SafeEcho.sanitize(raw);
    }

    /** 请求指纹：键序归一 JSON 的 SHA-256 hex（不与 TSP 互校，Java 侧去重域）。 */
    public static String signature(Map<String, Object> request) {
        return sha256Hex(writeJson(sorted(request)));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sorted(Map<String, Object> map) {
        Map<String, Object> out = new TreeMap<>();
        map.forEach((key, value) -> {
            if (value instanceof Map<?, ?> nested) {
                out.put(key, sorted((Map<String, Object>) nested));
            } else if (value instanceof List<?> list) {
                out.put(key, list.stream().map(MiningRunExe::sortedElement).toList());
            } else {
                out.put(key, value);
            }
        });
        return out;
    }

    private static Object sortedElement(Object value) {
        if (value instanceof Map<?, ?> nested) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) nested;
            return sorted(cast);
        }
        return value;
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("mining request serialization failed", e);
        }
    }

    private static String sha256Hex(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
