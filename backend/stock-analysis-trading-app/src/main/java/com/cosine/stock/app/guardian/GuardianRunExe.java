package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.GuardianErrors;
import com.cosine.stock.infrastructure.config.DataProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 守护 run 提交编排（票02；MiningRunExe.submit 骨架换皮 + 上游
 * api/guardian.py 单飞语义）：
 *
 * <ul>
 *   <li><b>单飞</b>：存在任何 ACTIVE run（跨用户全局）→ 409 GUARDIAN-ACTIVE
 *       「已有守护复验任务在运行」——前端按钮禁用依赖此契约（spec 关键决定 1）。</li>
 *   <li><b>签名/claim 去重归口在调度器</b>（票10 GuardianDailyScheduler）：上游
 *       start(force=False, run_id=claim) 的两层幂等（run_id 已存在返回已有
 *       manifest、同指纹命中复用）都在提交前判定——submit 本身不做去重，手动
 *       路径恒 force、调度路径先查后提。</li>
 *   <li><b>指纹</b>：{@code guardian-data-v1 + latest_enriched_date + profiles
 *       digest(文件名+mtime sha256)}（上游 guardian_schedule.py:44-59 对偶）。</li>
 *   <li><b>执行体接缝</b>：{@link GuardianRunExecutor}（票04 复验编排实现；
 *       虚拟线程 {@code guardian-{source}-{runId}}，取消在策略边界协作生效）。</li>
 * </ul>
 */
@Component
public class GuardianRunExe {

    private static final Logger log = LoggerFactory.getLogger(GuardianRunExe.class);

    /** 复验编排执行体接缝（票04 实现；单测注入桩）。 */
    public interface GuardianRunExecutor {
        void execute(GuardianRunRegistry.GuardianRun run);
    }

    private final GuardianRunRegistry registry;
    private final GuardianRunExecutor executor;
    private final DataProperties dataProperties;

    public GuardianRunExe(GuardianRunRegistry registry, GuardianRunExecutor executor,
                          DataProperties dataProperties) {
        this.registry = registry;
        this.executor = executor;
        this.dataProperties = dataProperties;
    }

    /**
     * 提交复验 run。request 形状（fail-closed 校验后原样落 PG request jsonb）：
     * {@code {strategy_ids: null|list, thresholds:{watch_pct, retire_pct, k_max},
     * mode: "recheck"|"combinations"}}（上游 run_guardian_runtime 输入 :105-118）。
     *
     * @param source  manual / scheduled（契约枚举）
     * @param runId   服务端生成 32 hex；调度 claim 可显式传入固定 claim id
     */
    public GuardianRunRegistry.GuardianRun submit(long userId, Map<String, Object> request,
                                                  String source, String runId) {
        if (!"manual".equals(source) && !"scheduled".equals(source)) {
            throw new BizException(GuardianErrors.PARAM_INVALID, "source 须为 manual 或 scheduled");
        }
        Map<String, Object> normalized = validate(request);
        // 单飞（全局跨用户；排队语义不存在——上游同语义直接拒绝）
        registry.findAnyActive().ifPresent(active -> {
            throw new BizException(GuardianErrors.ACTIVE_RUN_EXISTS, "已有守护复验任务在运行");
        });
        String id = runId != null ? runId
                : UUID.randomUUID().toString().replace("-", "");
        String signature = fingerprint(normalized);
        GuardianRunRegistry.GuardianRun run = registry.register(userId, id, source,
                signature, toJson(normalized));
        Thread.ofVirtual().name("guardian-" + source + "-" + id).start(() -> {
            try {
                registry.markRunning(run);
                executor.execute(run);
                // executor 正常返回即成功（取消协作退出由其内部落 cancelled）
                if (!run.done()) {
                    registry.complete(run, GuardianRunIndexRepositoryStatus.SUCCEEDED,
                            run.summary(), null);
                }
            } catch (Exception e) {
                log.error("guardian run {} execute failed: {}", id,
                        com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
                if (!run.done()) {
                    registry.complete(run, GuardianRunIndexRepositoryStatus.FAILED,
                            run.summary(),
                            com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
                }
            }
        });
        return run;
    }

    /** 状态常量间接引用（可读性；值与 infra 仓储同集）。 */
    private static final class GuardianRunIndexRepositoryStatus {
        static final String SUCCEEDED =
                com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository.STATUS_SUCCEEDED;
        static final String FAILED =
                com.cosine.stock.infrastructure.storage.guardian.GuardianRunIndexRepository.STATUS_FAILED;

        private GuardianRunIndexRepositoryStatus() {
        }
    }

    // ── 请求校验（fail-closed）──

    static final Set<String> MODES = Set.of("recheck", "combinations");

    Map<String, Object> validate(Map<String, Object> request) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        if (request == null) {
            request = Map.of();
        }
        Object mode = request.getOrDefault("mode", "recheck");
        if (!MODES.contains(String.valueOf(mode))) {
            throw new BizException(GuardianErrors.PARAM_INVALID,
                    "mode 须为 recheck 或 combinations");
        }
        normalized.put("mode", String.valueOf(mode));
        Object strategyIds = request.get("strategy_ids");
        if (strategyIds != null) {
            if (!(strategyIds instanceof List<?> list)) {
                throw new BizException(GuardianErrors.PARAM_INVALID,
                        "strategy_ids 须为 null 或字符串数组");
            }
            for (Object id : list) {
                String s = String.valueOf(id);
                if (!GuardianProfileStore.STRATEGY_ID.matcher(s).matches()) {
                    throw new BizException(GuardianErrors.PARAM_INVALID,
                            "非法策略 id: " + s);
                }
            }
            normalized.put("strategy_ids", list.stream().map(String::valueOf).toList());
        }
        Object thresholds = request.get("thresholds");
        if (thresholds != null) {
            if (!(thresholds instanceof Map<?, ?> t)) {
                throw new BizException(GuardianErrors.PARAM_INVALID,
                        "thresholds 须为对象");
            }
            Map<String, Object> clean = new LinkedHashMap<>();
            if (t.containsKey("watch_pct")) {
                clean.put("watch_pct", requirePct(t.get("watch_pct"), "watch_pct"));
            }
            if (t.containsKey("retire_pct")) {
                clean.put("retire_pct", requirePct(t.get("retire_pct"), "retire_pct"));
            }
            if (t.containsKey("k_max")) {
                int k;
                try {
                    k = Integer.parseInt(String.valueOf(t.get("k_max")).trim());
                } catch (NumberFormatException e) {
                    throw new BizException(GuardianErrors.PARAM_INVALID, "k_max 须为整数");
                }
                if (k < 2 || k > 4) {
                    throw new BizException(GuardianErrors.PARAM_INVALID,
                            "k_max 须在 [2,4] 内");
                }
                clean.put("k_max", k);
            }
            normalized.put("thresholds", clean);
        }
        return normalized;
    }

    private static double requirePct(Object raw, String name) {
        double d;
        try {
            d = Double.parseDouble(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw new BizException(GuardianErrors.PARAM_INVALID, name + " 须为数值");
        }
        if (!(d > 0 && d <= 1)) {
            throw new BizException(GuardianErrors.PARAM_INVALID,
                    name + " 须在 (0,1] 内");
        }
        return d;
    }

    /**
     * 数据/档案指纹（guardian-data-v1）：latest enriched 日期 + 档案目录
     * （文件名+mtime ns 排序）sha256——上游 guardian_schedule.py:44-59 对偶。
     * 数据面不可用（enriched 目录缺失）→ latest_enriched_date=null（指纹仍稳定）。
     */
    String fingerprint(Map<String, Object> normalizedRequest) {
        String latest = latestEnrichedDate();
        Map<String, Object> profileDigest = profileDigest();
        String payload = "guardian-data-v1|" + latest + "|" + profileDigest.get("count")
                + "|" + profileDigest.get("digest") + "|" + toJson(normalizedRequest);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("guardian fingerprint failed", e);
        }
    }

    /** latest enriched 分区日（enriched 日历锚；adopt 基线时点与 lab report 消费）。 */
    public String latestEnrichedDate() {
        Path enriched = Path.of(dataProperties.getDir(), "kline_daily_enriched");
        if (!Files.isDirectory(enriched)) {
            return null;
        }
        try (var stream = Files.list(enriched)) {
            return stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith("date="))
                    .map(n -> n.substring("date=".length()))
                    .max(String::compareTo)
                    .orElse(null);
        } catch (Exception e) {
            log.warn("guardian enriched calendar scan failed: {}",
                    com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
            return null;
        }
    }

    Map<String, Object> profileDigest() {
        Path root = Path.of(dataProperties.getDir(), "user_data", "strategy_guardian");
        Map<String, Object> out = new LinkedHashMap<>();
        int count = 0;
        StringBuilder digestSeed = new StringBuilder();
        if (Files.isDirectory(root)) {
            try (var stream = Files.list(root)) {
                List<Path> files = stream
                        .filter(p -> p.getFileName().toString().endsWith(".json"))
                        .filter(p -> !GuardianProfileStore.COMBINATIONS_FILE
                                .equals(p.getFileName().toString()))
                        .sorted(java.util.Comparator.comparing(
                                p -> p.getFileName().toString()))
                        .toList();
                for (Path p : files) {
                    count++;
                    digestSeed.append(p.getFileName()).append('@')
                            .append(Files.getLastModifiedTime(p).toInstant().toEpochMilli())
                            .append('\n');
                }
            } catch (Exception e) {
                log.warn("guardian profile digest scan failed: {}",
                        com.cosine.stock.client.util.SafeEcho.sanitize(e.toString()));
            }
        }
        String digest;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            digest = HexFormat.of().formatHex(md.digest(
                    digestSeed.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("guardian profile digest failed", e);
        }
        out.put("count", count);
        out.put("digest", digest);
        return out;
    }

    private static String toJson(Object value) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("guardian request serialization failed", e);
        }
    }
}
