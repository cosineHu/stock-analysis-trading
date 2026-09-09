package com.cosine.stock.app.mining;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.MiningErrors;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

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
 *   <li>配额闸（日配额/单用户并发 1，429）→ PG 索引 insert queued（双写）→
 *       launcher 异步编排（全局 Semaphore(1) 在 launcher 内排队）。</li>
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

    private final MiningRunRegistry registry;
    private final MiningSidecarLauncher launcher;
    private final MiningQuotaService quota;
    private final MiningDataPlane dataPlane;

    public MiningRunExe(MiningRunRegistry registry, MiningSidecarLauncher launcher,
                        MiningQuotaService quota, MiningDataPlane dataPlane) {
        this.registry = registry;
        this.launcher = launcher;
        this.quota = quota;
        this.dataPlane = dataPlane;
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
                    "asset_type 必须为 stock 或 etf: " + clean.get("asset_type"));
        }
        if (!BUDGET_PROFILES.contains(String.valueOf(clean.get("budget_profile")))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "未知预算档位: " + clean.get("budget_profile"));
        }
        Object factors = clean.get("factor_names");
        if (!(factors instanceof List<?> names) || names.isEmpty()
                || names.stream().anyMatch(name -> String.valueOf(name).isBlank())) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor_names 必须为非空字符串清单");
        }
        if (names.size() > MAX_FACTORS) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor_names 最多 " + MAX_FACTORS + " 个: " + names.size());
        }
        if (names.stream().distinct().count() != names.size()) {
            throw new BizException(MiningErrors.PARAM_INVALID, "factor_names 必须唯一");
        }
        Object strategies = clean.get("strategy_ids");
        if (!(strategies instanceof List<?> ids) || ids.isEmpty()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "strategy_ids 必须为非空清单");
        }
        if (ids.size() > 8) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "strategy_ids 最多 8 个: " + ids.size());
        }
        Object horizon = clean.get("forward_horizon");
        if (horizon != null && JSON.valueToTree(horizon).asInt(-1) != 1
                && JSON.valueToTree(horizon).asInt(-1) != 3
                && JSON.valueToTree(horizon).asInt(-1) != 5) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "forward_horizon 必须为 1/3/5: " + horizon);
        }
        return clean;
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
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
