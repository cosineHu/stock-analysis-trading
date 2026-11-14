package com.cosine.stock.app.guardian;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.GuardianErrors;
import com.cosine.stock.client.util.SafeEcho;
import com.cosine.stock.infrastructure.config.DataProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 挖掘发布 → 守护自动入护的旁路面（票09；对偶上游
 * services/mining_candidates.py:193-266）：
 *
 * <ul>
 *   <li><b>名额门</b> {@code lab_mined_slot_limit}（[0,50]，0=不限）：发布前
 *       活跃 {@code mined_} 前缀策略数已满 → 409（候选留待位，不删除——上游
 *       发布被拒同语义）；</li>
 *   <li><b>mining_gate 基线旁路</b>：发布成功后 create_baseline
 *       (kind="mining_gate", objective="sharpe", data_as_of=最新 enriched 分区日,
 *       metrics={score, oos_return, oos_worst_sharpe, valid_folds,
 *       oos_positive_fold_ratio, confidence}, provenance={origin_run_id,
 *       candidate_signature, algorithm_version})——score 取挖掘稳健分（v3
 *       score 列回退 oos_sharpe，上游 :243-248 同口径）；落档失败<b>只告警不
 *       阻断发布</b>（:263-266）；create_baseline 幂等——重复发布不覆盖历史。</li>
 * </ul>
 *
 * <p>诚实登记：mined_ 策略是渲染的 Python 策略文件，Java 回测引擎（26 内建）
 * 不执行它们 → 守护复验段回测将按「段失败」诚实降级（档案留 pending，直至
 * composite/Python 策略面接入）。基线本身是发布事实的记录面，不受影响。
 */
@Component
public class GuardianMiningGateExe {

    private static final Logger log = LoggerFactory.getLogger(GuardianMiningGateExe.class);
    /** 发布策略 id 前缀（MiningCandidatePromotionExe.PUBLISHED_PREFIX 同口径）。 */
    public static final String MINED_PREFIX = "mined_";

    private final GuardianProfileStore profiles;
    private final GuardianConfigExe config;
    private final DataProperties dataProperties;

    public GuardianMiningGateExe(GuardianProfileStore profiles, GuardianConfigExe config,
                                 DataProperties dataProperties) {
        this.profiles = profiles;
        this.config = config;
        this.dataProperties = dataProperties;
    }

    /**
     * 发布名额门：活跃 mined_ 策略数 ≥ limit（limit>0）→ 409。在 publish 的
     * 渲染/落盘之前调用（上游 :193-213 同位置）。
     */
    public void enforceMinedSlotLimit() {
        int limit = config.load().labMinedSlotLimit();
        if (limit <= 0) {
            return;   // 0=不限
        }
        int active = countMinedStrategies();
        if (active >= limit) {
            throw new BizException(
                    GuardianErrors.ACTIVE_RUN_EXISTS,
                    "挖掘策略发布名额已满（" + active + "/" + limit + "，"
                            + "守护配置 lab_mined_slot_limit）；请先 drop 部分策略或调高名额");
        }
    }

    /**
     * 发布成功后的守护旁路（失败只告警，不阻断发布——上游 :263-266 同语义）。
     *
     * @param row 挖掘候选产物行（score/oos_* /confidence/origin_run_id/
     *            candidate_signature 键，读自 worker 产物）
     */
    public void onPublished(Map<String, Object> row, String publishedId) {
        try {
            Map<String, Object> metrics = new LinkedHashMap<>();
            Double score = doubleOf(row.get("score"));
            if (score == null) {
                score = doubleOf(row.get("oos_sharpe"));   // 上游 :243-248 回退口径
            }
            metrics.put("score", score);
            metrics.put("oos_return", row.get("oos_return"));
            metrics.put("oos_worst_sharpe", row.get("oos_worst_sharpe"));
            metrics.put("valid_folds", row.get("valid_folds"));
            metrics.put("oos_positive_fold_ratio", row.get("oos_positive_fold_ratio"));
            metrics.put("confidence", row.get("confidence"));
            Map<String, Object> provenance = new LinkedHashMap<>();
            provenance.put("origin_run_id", row.get("origin_run_id"));
            provenance.put("candidate_signature", row.get("candidate_signature"));
            provenance.put("algorithm_version", "mining-gate-v1");
            profiles.createBaseline(publishedId, "mining_gate", "sharpe",
                    latestEnrichedDate(), metrics, provenance);
        } catch (Exception e) {
            log.warn("guardian mining_gate baseline bypass failed (publish unaffected): {} {}",
                    publishedId, SafeEcho.sanitize(e.toString()));
        }
    }

    /** 活跃 mined_ 策略数（strategies/custom 目录文件面——lab report slots 同口径）。 */
    public int countMinedStrategies() {
        Path custom = Path.of(dataProperties.getDir(), "strategies", "custom");
        if (!Files.isDirectory(custom)) {
            return 0;
        }
        try (var stream = Files.list(custom)) {
            return (int) stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith(MINED_PREFIX) && n.endsWith(".py"))
                    .count();
        } catch (Exception e) {
            log.warn("mined strategy count scan failed: {}",
                    SafeEcho.sanitize(e.toString()));
            return 0;
        }
    }

    private String latestEnrichedDate() {
        Path enriched = Path.of(dataProperties.getDir(), "kline_daily_enriched");
        if (!Files.isDirectory(enriched)) {
            return null;
        }
        try (var stream = Files.list(enriched)) {
            return stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith("date="))
                    .max(String::compareTo)
                    .map(n -> n.substring("date=".length()))
                    .orElse(null);
        } catch (Exception e) {
            log.warn("guardian enriched calendar scan failed: {}",
                    SafeEcho.sanitize(e.toString()));
            return null;
        }
    }

    private static Double doubleOf(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue())
                ? n.doubleValue() : null;
    }
}
