package com.cosine.stock.app.mining;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.factor.CandidateExe;
import com.cosine.stock.app.guardian.GuardianMiningGateExe;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.storage.factor.ResearchCandidateRepository.CandidateRow;
import com.cosine.stock.infrastructure.storage.mining.MiningRunIndexRepository;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 挖掘候选升格/发布（票 M4.5-05④⑤；TSP {@code mining_candidates.py}
 * promote/publish 语义 + 工单裁决）。候选行读自 worker 产物
 * {@code DATA_DIR/research/mining/runs/{run_id}/candidates.parquet}
 * （{@link MiningResultProjector#readArtifact}，NaN/Inf 已清洗为 null）。
 *
 * <p><b>promote</b>：候选行 → research_candidates PG 行（V22 provenance 列
 * origin_run_id + candidate_signature 承载幂等键，部分唯一索引
 * uq_research_candidates_provenance 兜底并发）。幂等语义（TSP
 * create_or_get_by_provenance）：同 user + origin_run_id + candidate_signature
 * 已存在 → 直接返回既有行，不重复入库。
 *
 * <p><b>裁量声明（CandidateExe 复用方式）</b>：V18 CHECK 与
 * {@code CandidateExe.requireStatus} 应用层白名单均为
 * pending/validated/rejected——{@code status='promoted'} 无法经
 * {@code CandidateExe.create} 落库（其 status 白名单在既有文件，本票禁改），
 * 且 TSP promote 的 metrics 键（oos_* 系）不在其策略 metrics 白名单内。故按
 * 工单「查重与回写需要 SQL → JdbcTemplate」裁决直接 INSERT（含 provenance 列 +
 * status='promoted'，单语句原子），响应形状复用 {@link CandidateExe#toPayload}；
 * provenance 五键中 origin_run_id/candidate_signature 以 V22 列为权威不入
 * config，regime_state/algorithm_version/methodology_version 无独立列、随
 * config jsonb 留痕（TSP _promotion_config 同款）。每用户 200 条上限不在此
 * 重抄（CandidateExe CRUD 面约束，promote 是溯源幂等面而非自由创建）。
 *
 * <p><b>publish</b>：达标门复用 {@link MiningResultProjector#gate}（≥2 有效折/
 * 正折比≥2/3/OOS sharpe≥0.5/回撤≥-25%/OOS 笔数≥60，confidence=low 天然不达标）
 * 不过 → {@link MiningErrors#GATE_NOT_QUALIFIED}（409 语义，消息含全部
 * reasons；HTTP 映射归控制器/GlobalExceptionHandler，adapter 侧由主线接线）。
 * factor_rank 候选渲染 {@code _render_factor_strategy} 机械移植模板（META/
 * SCORING/DIRECTIONS 用 Python 字面量 repr：单引号字符串/True/False/None/浮点
 * 保 .0 形态）→ {@code DATA_DIR/strategies/custom/mined_<hash>.py}（同内容
 * 幂等跳过）→ {@code python -m py_compile} 一次性进程语法校验（env 白名单同
 * MiningSidecarLauncher 键集——密钥零进入红线；失败删文件回滚）。
 * <b>published_id 裁决</b>：TSP blake2b(digest_size=10) JDK 无对应，工单裁决
 * {@code mined_ + sha256(runId+":"+signature)[0:20]}（Java 侧去重域，不与 TSP
 * 互校）。existing_strategy 候选发布 = 达标门后回链原策略 id（在册校验走
 * {@link StrategyRegistry}；TSP matrix_native/research_only 深校验无对应元数据
 * 面，不重抄）。
 *
 * <p><b>签名校验</b>：{@link #computeCandidateSignature}（TSP 同名函数移植——
 * 纯字符串拼装可精确移植，%g 格式含）对 definition 重算，行内/请求/重算三方
 * 一致才放行。
 */
@Component
public class MiningCandidatePromotionExe {

    private static final Logger log = LoggerFactory.getLogger(MiningCandidatePromotionExe.class);

    /** 发布策略 id 前缀（工单口径 mined_；TSP mined_factor_ 的 SHA-256 替代裁决）。 */
    private static final String PUBLISHED_PREFIX = "mined_";

    /** published_id 十六进制长度（SHA-256 前 20——工单裁决）。 */
    private static final int PUBLISHED_ID_HEX = 20;

    /** 候选定义字节上限（TSP _MAX_DEFINITION_BYTES）。 */
    private static final int MAX_DEFINITION_BYTES = 16 * 1024;

    /** py_compile 一次性进程超时（秒；超时 destroy + 删文件回滚）。 */
    private static final int PY_COMPILE_TIMEOUT_SECONDS = 30;

    /** py_compile 子进程环境白名单单点：{@link PythonProcessPolicy#ENV_WHITELIST}
     *  （审查 S2 红线：宿主其余变量含密钥类一律不进子进程）。 */
    private static final String[] PY_ENV_WHITELIST = PythonProcessPolicy.ENV_WHITELIST;

    /** 候选指标白名单（TSP _candidate_metrics 同序；confidence 为字符串标量）。 */
    private static final List<String> METRIC_FIELDS = List.of(
            "oos_sharpe", "oos_return", "oos_max_drawdown", "oos_positive_fold_ratio",
            "oos_n_trades", "valid_folds", "skipped_folds", "confidence");

    private static final Set<String> FACTOR_DEFINITION_FIELDS =
            Set.of("kind", "factor_names", "scoring", "directions");
    private static final Set<String> EXISTING_DEFINITION_FIELDS = Set.of("kind", "strategy_id");

    /**
     * publish 模板（TSP _render_factor_strategy f-string 逐字移植；%s = META/
     * SCORING/DIRECTIONS 的 Python 字面量 repr，尾行带换行）。docstring 的
     * {@code """} 以转义序列书写（Java 文本块容纳不了三连引号）。
     */
    private static final String FACTOR_STRATEGY_TEMPLATE =
            "\"\"\"Trusted factor-rank strategy published from a mining run.\"\"\"\n"
            + "from app.strategy.builtin.factor_rank_research import "
            + "FactorRankResearchMatrixStrategy\n"
            + "\n"
            + "META = %s\n"
            + "\n"
            + "EXECUTION_BACKEND = \"matrix_native\"\n"
            + "ENTRY_SIGNALS = [\"signal_factor_rank_entry\"]\n"
            + "EXIT_SIGNALS = [\"signal_factor_rank_exit\"]\n"
            + "STOP_LOSS = -0.08\n"
            + "MAX_HOLD_DAYS = 30\n"
            + "\n"
            + "SCORING = %s\n"
            + "DIRECTIONS = %s\n"
            + "MATRIX_STRATEGY = FactorRankResearchMatrixStrategy(SCORING, DIRECTIONS)\n";

    private final MiningDataPlane dataPlane;
    private final MiningResultProjector projector;
    private final MiningRunRegistry registry;
    private final StrategyRegistry strategies;
    private final MiningSidecarProperties properties;
    private final JdbcTemplate jdbc;
    private final GuardianMiningGateExe guardianGate;

    public MiningCandidatePromotionExe(MiningDataPlane dataPlane,
                                       MiningResultProjector projector,
                                       MiningRunRegistry registry,
                                       StrategyRegistry strategies,
                                       MiningSidecarProperties properties,
                                       JdbcTemplate jdbc,
                                       GuardianMiningGateExe guardianGate) {
        this.dataPlane = dataPlane;
        this.projector = projector;
        this.registry = registry;
        this.strategies = strategies;
        this.properties = properties;
        this.jdbc = jdbc;
        this.guardianGate = guardianGate;
    }

    // ─────────────────────────────────────────────── promote

    /**
     * 升格候选为研究候选（status='promoted'）：产物行校验 → provenance 幂等查重
     * → PG 直插（单语句原子，唯一索引兜底并发双击）。
     *
     * @return 候选载荷（TSP CandidateStore item 形状，{@link CandidateExe#toPayload}）
     */
    public Map<String, Object> promote(long userId, String runId, String signature) {
        Loaded loaded = load(userId, runId, signature);
        Optional<CandidateRow> existing = findByProvenance(userId, runId, signature);
        if (existing.isPresent()) {
            return CandidateExe.toPayload(existing.get());   // 幂等：不重复入库
        }
        Promotion promo = promotionConfig(runId, signature, loaded);
        String id = UUID.randomUUID().toString().replace("-", "");
        try {
            jdbc.update("""
                    INSERT INTO research_candidates (id, user_id, kind, name, source_id,
                                                     config, metrics, data_as_of, status,
                                                     origin_run_id, candidate_signature,
                                                     created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, now(), now())
                    """, id, userId, promo.kind(), promo.name(), promo.sourceId(),
                    writeJson(promo.config()), writeJson(promo.metrics()), promo.dataAsOf(),
                    "promoted", runId, signature);
        } catch (DuplicateKeyException e) {
            // 并发双 promote：唯一索引裁决，回读既有行（与 create_or_get_by_provenance 同语义）
            log.info("mining candidate promote raced for run {} / {}, returning existing row",
                    runId, MiningRunExe.safe(signature));
        }
        return CandidateExe.toPayload(findByProvenance(userId, runId, signature)
                .orElseThrow(() -> new BizException(MiningErrors.RUN_STATE_INVALID,
                        "候选写入后不可读: " + MiningRunExe.safe(signature))));
    }

    // ─────────────────────────────────────────────── publish

    /**
     * 发布候选为自定义策略：达标门（409 语义）→ 渲染 → 落盘（同内容幂等跳过）
     * → py_compile 校验（失败回滚）。
     *
     * @return {@code {ok:true, strategy_id:<published_id>}}
     */
    public Map<String, Object> publish(long userId, String runId, String signature) {
        Loaded loaded = load(userId, runId, signature);
        Map<String, Object> gate = MiningResultProjector.gate(
                str(loaded.row().get("confidence")),
                intOf(loaded.row().get("valid_folds")),
                dbl(loaded.row().get("oos_positive_fold_ratio")),
                dbl(loaded.row().get("oos_sharpe")),
                dbl(loaded.row().get("oos_max_drawdown")),
                intOf(loaded.row().get("oos_n_trades")));
        @SuppressWarnings("unchecked")
        List<String> reasons = (List<String>) gate.get("reasons");
        if (!Boolean.TRUE.equals(gate.get("qualified"))) {
            // 409 语义（GlobalExceptionHandler CONFLICT 集）：消息携带全部 reasons 供前端归因
            throw new BizException(MiningErrors.GATE_NOT_QUALIFIED,
                    "候选未达发布门槛: " + String.join("; ", reasons));
        }

        Map<String, Object> definition = loaded.definition();
        if ("existing_strategy".equals(definition.get("kind"))) {
            String publishedId = str(definition.get("strategy_id"));
            if (strategies.find(publishedId).isEmpty()) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "published strategy is not publicly discoverable: "
                                + MiningRunExe.safe(publishedId));
            }
            verifyPublicationBacklink(loaded.row(), publishedId);
            Map<String, Object> published = published(publishedId);
            guardianGate.onPublished(loaded.row(), publishedId);   // 幂等：重复发布不覆盖历史
            return published;
        }

        guardianGate.enforceMinedSlotLimit();   // 票09：名额门（新发布前，409 留待位）
        String publishedId = publishedId(runId, signature);
        verifyPublicationBacklink(loaded.row(), publishedId);
        String source = renderFactorStrategy(loaded, publishedId);
        publishOrVerifySource(publishedId, source);
        Map<String, Object> published = published(publishedId);
        guardianGate.onPublished(loaded.row(), publishedId);   // 守护旁路：失败只告警
        return published;
    }

    private static Map<String, Object> published(String publishedId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("strategy_id", publishedId);
        return out;
    }

    // ─────────────────────────────────────────────── 装载/校验（TSP _load_candidate）

    /** 一次装载的候选上下文（run 索引行 + 产物行 + definition + summary）。 */
    private record Loaded(MiningRunIndexRepository.MiningRunRow run, Map<String, Object> row,
                          Map<String, Object> definition, JsonNode summary) {
    }

    private Loaded load(long userId, String runId, String signature) {
        if (signature == null || signature.isBlank()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "candidate signature must not be empty");
        }
        MiningRunIndexRepository.MiningRunRow run = registry.indexRow(userId, runId)
                .orElseThrow(() -> new BizException(MiningErrors.RUN_NOT_FOUND,
                        "mining run or candidate not found"));
        // TSP SUCCESS_RUN_STATUSES：仅成功族 run 可升格（V20 终态白名单子集）
        if (!SUCCESS_RUN_STATUSES.contains(run.status())) {
            throw new BizException(MiningErrors.RUN_STATE_INVALID,
                    "mining candidates require a successful run (当前: " + run.status() + ")");
        }
        Path runDir = dataPlane.dataDir().resolve("research").resolve("mining")
                .resolve("runs").resolve(runId);
        if (!Files.isRegularFile(runDir.resolve("candidates.parquet"))) {
            throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                    "mining candidates artifact is unavailable");
        }
        List<Map<String, Object>> rows = projector.readArtifact(runDir, "candidates");
        List<Map<String, Object>> matches = rows.stream()
                .filter(row -> signature.equals(str(row.get("signature"))))
                .toList();
        if (matches.isEmpty()) {
            throw new BizException(MiningErrors.RUN_NOT_FOUND,
                    "mining run or candidate not found");
        }
        if (matches.size() > 1) {
            throw new BizException(MiningErrors.RUN_STATE_INVALID,
                    "mining candidates artifact contains a duplicate signature");
        }
        Map<String, Object> row = matches.getFirst();
        JsonNode summary = parse(run.summaryJson());
        Map<String, Object> definition = validateDefinition(run, row, signature);
        return new Loaded(run, row, definition, summary);
    }

    /** V20 成功族终态（TSP SUCCESS_RUN_STATUSES 同集；promote/publish 门槛）。 */
    private static final Set<String> SUCCESS_RUN_STATUSES = Set.of(
            MiningRunIndexRepository.STATUS_SUCCEEDED,
            MiningRunIndexRepository.STATUS_SUCCEEDED_BUDGET_EXHAUSTED);

    /**
     * 定义/行元数据校验（TSP _validate_definition 移植）：kind 字段集全等、行
     * kind 匹配、name/regime_state、因子面完整性、签名三方一致。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> validateDefinition(MiningRunIndexRepository.MiningRunRow run,
                                                   Map<String, Object> row, String signature) {
        String raw = str(row.get("definition_json"));
        if (raw.isEmpty() || raw.getBytes(StandardCharsets.UTF_8).length > MAX_DEFINITION_BYTES) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining candidate definition is unavailable");
        }
        JsonNode node;
        try {
            node = MiningRunExe.JSON.readTree(raw);
        } catch (IOException e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining candidate definition is invalid");
        }
        if (!node.isObject()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining candidate definition must be an object");
        }
        Map<String, Object> definition = MiningRunExe.JSON.convertValue(node, Map.class);
        Object kind = definition.get("kind");
        Set<String> expectedFields;
        String expectedRowKind;
        if ("factor_rank".equals(kind)) {
            expectedFields = FACTOR_DEFINITION_FIELDS;
            expectedRowKind = "factor_combination";
        } else if ("existing_strategy".equals(kind)) {
            expectedFields = EXISTING_DEFINITION_FIELDS;
            expectedRowKind = "existing_strategy";
        } else {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "unsupported mining candidate kind");
        }
        if (!expectedFields.equals(definition.keySet())) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining candidate definition contains unsupported fields");
        }
        if (!expectedRowKind.equals(str(row.get("kind")))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining candidate kind does not match its definition");
        }
        String name = str(row.get("name"));
        if (name.isEmpty() || name.length() > 80
                || !"overall".equals(str(row.get("regime_state")))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining candidate row metadata is invalid");
        }
        if ("factor_rank".equals(kind)) {
            validateFactorDefinition(run, row, definition);
        } else {
            validateExistingDefinition(run, row, definition);
        }
        String computed = computeCandidateSignature(definition);
        if (!signature.equals(str(row.get("signature"))) || !computed.equals(signature)) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining candidate signature does not match its definition");
        }
        Object score = row.get("score");
        if (score != null && !(score instanceof Number number
                && Double.isFinite(number.doubleValue()))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "candidate score must be finite");
        }
        return definition;
    }

    /** factor_rank 定义完整性（TSP _validate_factor_definition 移植）。 */
    private void validateFactorDefinition(MiningRunIndexRepository.MiningRunRow run,
                                          Map<String, Object> row,
                                          Map<String, Object> definition) {
        List<String> factorNames = stringList(definition.get("factor_names"));
        if (factorNames.isEmpty() || factorNames.size() > 4
                || factorNames.stream().anyMatch(String::isEmpty)
                || factorNames.stream().distinct().count() != factorNames.size()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor candidate must contain 1 to 4 unique factors");
        }
        if (!(definition.get("scoring") instanceof Map<?, ?> scoring)
                || !scoring.keySet().equals(new LinkedHashSet<>(factorNames))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor scoring keys must exactly match factor names");
        }
        if (!(definition.get("directions") instanceof Map<?, ?> directions)
                || !directions.keySet().equals(new LinkedHashSet<>(factorNames))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor direction keys must exactly match factor names");
        }
        for (String factorName : factorNames) {
            Double weight = dbl(scoring.get(factorName));
            if (weight == null || weight <= 0.0) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "factor weights must be finite and positive");
            }
            if (!"high".equals(directions.get(factorName))
                    && !"low".equals(directions.get(factorName))) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "factor directions must be high or low");
            }
        }
        List<String> selected = new ArrayList<>();
        parse(run.requestJson()).path("factor_names").forEach(item -> selected.add(item.asText()));
        if (!new LinkedHashSet<>(selected).containsAll(factorNames)) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor candidate contains factors absent from its origin request");
        }
        List<String> persisted = jsonStringList(row.get("factor_names_json"));
        if (!persisted.equals(factorNames) || row.get("strategy_id") != null) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor candidate columns do not match its definition");
        }
    }

    /** existing_strategy 定义完整性（TSP _validate_existing_definition 移植）。 */
    private void validateExistingDefinition(MiningRunIndexRepository.MiningRunRow run,
                                            Map<String, Object> row,
                                            Map<String, Object> definition) {
        String strategyId = str(definition.get("strategy_id"));
        if (strategyId.isEmpty()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "existing candidate strategy ID is invalid");
        }
        List<String> selected = new ArrayList<>();
        parse(run.requestJson()).path("strategy_ids").forEach(item -> selected.add(item.asText()));
        if (!selected.contains(strategyId)) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "existing candidate was absent from its origin request");
        }
        if (!strategyId.equals(str(row.get("strategy_id")))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "existing candidate strategy ID does not match its definition");
        }
        if (strategies.find(strategyId).isEmpty()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "published strategy is not publicly discoverable: "
                            + MiningRunExe.safe(strategyId));
        }
    }

    /**
     * 候选定义签名（TSP compute_candidate_signature 逐字移植）：existing_strategy
     * = {@code strategy:<id>}；factor_rank =
     * {@code factor:<names>|w:<%g weights>|d:<±1>}。
     */
    static String computeCandidateSignature(Map<String, Object> definition) {
        Object kind = definition.get("kind");
        if ("existing_strategy".equals(kind)) {
            String strategyId = str(definition.get("strategy_id"));
            if (strategyId.isEmpty()) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "existing strategy candidate requires strategy_id");
            }
            return "strategy:" + strategyId;
        }
        if (!"factor_rank".equals(kind)) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "unsupported mining candidate kind");
        }
        List<String> factorNames = stringList(definition.get("factor_names"));
        if (factorNames.isEmpty()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor candidate requires factor_names");
        }
        if (!(definition.get("scoring") instanceof Map<?, ?> scoring)
                || !scoring.keySet().equals(new LinkedHashSet<>(factorNames))
                || !(definition.get("directions") instanceof Map<?, ?> directions)
                || !directions.keySet().equals(new LinkedHashSet<>(factorNames))) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "factor candidate scoring/direction keys must match factor_names");
        }
        List<String> weights = new ArrayList<>();
        List<String> directionValues = new ArrayList<>();
        for (String factorName : factorNames) {
            if (factorName.isEmpty()) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "factor names must be non-empty strings");
            }
            Double weight = dbl(scoring.get(factorName));
            if (weight == null || weight <= 0.0) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "factor weights must be finite and positive");
            }
            String direction = str(directions.get(factorName));
            if (!"high".equals(direction) && !"low".equals(direction)) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "factor directions must be high or low");
            }
            weights.add(pyGFormat(weight));
            directionValues.add("high".equals(direction) ? "1" : "-1");
        }
        return "factor:" + String.join(",", factorNames)
                + "|w:" + String.join(",", weights)
                + "|d:" + String.join(",", directionValues);
    }

    // ─────────────────────────────────────────────── promote 配置（TSP _promotion_config）

    /** promote 入库载荷（kind/source_id/config/metrics/data_as_of）。 */
    private record Promotion(String kind, String name, String sourceId,
                             Map<String, Object> config, Map<String, Object> metrics,
                             LocalDate dataAsOf) {
    }

    private Promotion promotionConfig(String runId, String signature, Loaded loaded) {
        JsonNode request = parse(loaded.run().requestJson());
        JsonNode summary = loaded.summary();
        Map<String, Object> row = loaded.row();
        Map<String, Object> definition = loaded.definition();

        // TSP common 面（start/end 可空原样透传；费率缺省与 MiningRunExe 缺省同源）
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("start", text(request, "start"));
        config.put("end", text(request, "end"));
        String assetType = text(request, "asset_type");
        config.put("asset_type", assetType == null || assetType.isEmpty() ? "stock" : assetType);
        config.put("matching", "open_t+1");
        config.put("entry_fill", "open_t+1");
        config.put("exit_fill", "open_t+1");
        config.put("commission_pct", request.path("commission_pct").asDouble(0.0002));
        config.put("stamp_tax_pct", request.path("stamp_tax_pct").asDouble(0.0005));
        config.put("slippage_bps", request.path("slippage_bps").asDouble(5.0));
        config.put("mode", "position");
        config.put("minute_fill", false);
        // provenance 无独立列的三键随 config 留痕（origin_run_id/candidate_signature 走列）
        String regimeState = str(row.get("regime_state"));
        config.put("regime_state", regimeState.isEmpty() ? "overall" : regimeState);
        String algorithmVersion = text(summary, "algorithm_version");
        config.put("algorithm_version", algorithmVersion == null ? "mining_v2" : algorithmVersion);
        String methodologyVersion = text(summary, "methodology_version");
        config.put("methodology_version",
                methodologyVersion == null ? "factor_v2" : methodologyVersion);

        String name = str(row.get("name")).isEmpty() ? signature : str(row.get("name"));
        if (name.length() > 80) {
            name = name.substring(0, 80);   // TSP [:80] 截断
        }
        String sourceId;
        if ("existing_strategy".equals(definition.get("kind"))) {
            String strategyId = str(definition.get("strategy_id"));
            sourceId = strategyId;
            config.put("strategy_id", strategyId);
        } else {
            List<String> factorNames = stringList(definition.get("factor_names"));
            @SuppressWarnings("unchecked")
            Map<String, Object> scoring = (Map<String, Object>) definition.get("scoring");
            @SuppressWarnings("unchecked")
            Map<String, Object> directions = (Map<String, Object>) definition.get("directions");
            sourceId = publishedId(runId, signature);
            config.put("strategy_id", sourceId);
            config.put("factor_names", factorNames);
            config.put("directions", factorNames.stream()
                    .map(factorName -> str(directions.get(factorName))).toList());
            config.put("weights", factorNames.stream()
                    .map(factorName -> dbl(scoring.get(factorName))).toList());
        }
        return new Promotion("strategy", name, sourceId, config,
                candidateMetrics(row), dataAsOf(summary));
    }

    /** 行指标白名单摘取（TSP _candidate_metrics：null 跳过、数值须有限）。 */
    private static Map<String, Object> candidateMetrics(Map<String, Object> row) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        for (String field : METRIC_FIELDS) {
            Object value = row.get(field);
            if (value == null) {
                continue;
            }
            if ("confidence".equals(field)) {
                String text = str(value);
                if (text.isEmpty() || text.length() > 32) {
                    throw new BizException(MiningErrors.PARAM_INVALID,
                            "candidate confidence is invalid");
                }
                metrics.put(field, text);
                continue;
            }
            Double number = dbl(value);
            if (number == null) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "candidate metric " + field + " must be finite");
            }
            metrics.put(field, number);
        }
        return metrics;
    }

    /** summary.data_as_of → 日期（缺省 null 宽容——列可空；不可解析 fail-closed）。 */
    private static LocalDate dataAsOf(JsonNode summary) {
        String text = text(summary, "data_as_of");
        if (text == null) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (RuntimeException e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining summary data_as_of is invalid: " + MiningRunExe.safe(text));
        }
    }

    // ─────────────────────────────────────────────── publish 渲染/落盘

    /** 已发布回链一致性（TSP _validate_publication_backlink：产物行回链 ≠ 计算值 → 拒绝）。 */
    private static void verifyPublicationBacklink(Map<String, Object> row, String publishedId) {
        String existing = str(row.get("published_strategy_id"));
        if (!existing.isEmpty() && !existing.equals(publishedId)) {
            throw new BizException(MiningErrors.RUN_STATE_INVALID,
                    "candidate publication backlink is inconsistent");
        }
    }

    /**
     * published_id = {@code mined_<sha256(runId:signature)[0:20]>}（工单裁决：
     * JDK 无 BLAKE2，SHA-256 前 20 hex 替代 TSP blake2b(10)，Java 侧去重域）。
     */
    static String publishedId(String runId, String signature) {
        return PUBLISHED_PREFIX + sha256Hex(runId + ":" + signature)
                .substring(0, PUBLISHED_ID_HEX);
    }

    /**
     * TSP {@code _render_factor_strategy} 机械移植：模板逐字对齐（见
     * {@link #FACTOR_STRATEGY_TEMPLATE}）；META 键序 = TSP dict 字面量插入序。
     */
    private String renderFactorStrategy(Loaded loaded, String strategyId) {
        JsonNode request = parse(loaded.run().requestJson());
        String assetType = text(request, "asset_type");
        assetType = assetType == null || assetType.isEmpty() ? "stock" : assetType;
        if (!"stock".equals(assetType) && !"etf".equals(assetType)) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "mining origin asset_type is invalid");
        }
        Map<String, Object> row = loaded.row();
        Map<String, Object> definition = loaded.definition();
        List<String> factorNames = stringList(definition.get("factor_names"));
        @SuppressWarnings("unchecked")
        Map<String, Object> scoringDef = (Map<String, Object>) definition.get("scoring");
        @SuppressWarnings("unchecked")
        Map<String, Object> directionsDef = (Map<String, Object>) definition.get("directions");
        Map<String, Object> scoring = new LinkedHashMap<>();
        Map<String, Object> directions = new LinkedHashMap<>();
        for (String factorName : factorNames) {
            scoring.put(factorName, dbl(scoringDef.get(factorName)));
            directions.put(factorName, str(directionsDef.get(factorName)));
        }

        // TSP params 三条目（entry_score/exit_score 浮点、top_rank 整数——
        // pyRepr 按 Double/Integer 分别渲染 .0 形态/整形态）
        List<Object> params = new ArrayList<>();
        params.add(paramDict("entry_score", "Entry minimum score", "float",
                70.0, 0.0, 100.0, 5.0));
        params.add(paramDict("exit_score", "Exit maximum score", "float",
                40.0, 0.0, 100.0, 5.0));
        params.add(paramDict("top_rank", "Daily selection limit", "int", 20, 1, 100, 1));

        String algorithmVersion = text(loaded.summary(), "algorithm_version");
        String methodologyVersion = text(loaded.summary(), "methodology_version");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("id", strategyId);
        meta.put("name", str(row.get("name")));
        meta.put("description", "Published mining factor-rank candidate");
        meta.put("tags", List.of("mining", "factor-rank"));
        meta.put("asset_types", List.of(assetType));
        meta.put("timeframes", List.of("1d"));
        meta.put("research_only", false);
        meta.put("origin_run_id", loaded.run().runId());
        meta.put("candidate_signature", str(row.get("signature")));
        meta.put("mining_algorithm_version",
                algorithmVersion == null ? "mining_v2" : algorithmVersion);
        meta.put("factor_methodology_version",
                methodologyVersion == null ? "factor_v2" : methodologyVersion);
        meta.put("params", params);
        meta.put("scoring", Map.of());
        meta.put("order_by", "score");
        meta.put("descending", true);
        meta.put("limit", 100);

        return String.format(FACTOR_STRATEGY_TEMPLATE,
                pyRepr(meta), pyRepr(scoring), pyRepr(directions));
    }

    /** TSP params 条目（id/label/type/default/min/max/step 固定七键）。 */
    private static Map<String, Object> paramDict(String id, String label, String type,
                                                 Object def, Object min, Object max,
                                                 Object step) {
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("id", id);
        param.put("label", label);
        param.put("type", type);
        param.put("default", def);
        param.put("min", min);
        param.put("max", max);
        param.put("step", step);
        return param;
    }

    /**
     * 落盘（同内容幂等跳过；异内容 = id 冲突拒绝）：临时文件 + 原子替换
     * （TSP _publish_or_verify_source temp+link 同语义）→ py_compile 语法校验
     * （失败删文件回滚，fail-closed 400）。
     */
    private void publishOrVerifySource(String publishedId, String source) {
        Path root = dataPlane.dataDir().resolve("strategies").resolve("custom");
        Path target = root.resolve(publishedId + ".py");
        try {
            if (Files.exists(target)) {
                // 幂等面：同内容跳过写入；异内容 = 哈希碰撞/外部篡改，拒绝
                if (!Files.readString(target, StandardCharsets.UTF_8).equals(source)) {
                    throw new BizException(MiningErrors.PARAM_INVALID,
                            "strategy ID collision: " + publishedId);
                }
                return;
            }
            Files.createDirectories(root);
            Path temporary = root.resolve("." + publishedId + "."
                    + UUID.randomUUID().toString().replace("-", "") + ".tmp");
            Files.writeString(temporary, source, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (FileAlreadyExistsException e) {
                // 并发同 id 发布：同内容幂等收敛，异内容拒绝（临时文件清理）
                if (!Files.readString(target, StandardCharsets.UTF_8).equals(source)) {
                    throw new BizException(MiningErrors.PARAM_INVALID,
                            "strategy ID collision: " + publishedId);
                }
                deleteQuietly(temporary);
                return;
            } catch (IOException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (BizException e) {
            throw e;
        } catch (IOException e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "failed to create strategy source: "
                            + MiningRunExe.safe(String.valueOf(e.getMessage())));
        }
        pyCompile(target);
    }

    /**
     * 一次性 {@code python -m py_compile} 语法校验：env 白名单（密钥零进入），
     * {@value #PY_COMPILE_TIMEOUT_SECONDS}s 超时 destroy；非 0 退出/超时 → 删除
     * 产物文件 + 400（编译输出摘要经 safe() 白名单——stderr 可能回显渲染源中的
     * 用户候选名，票03 口径）。
     */
    private void pyCompile(Path file) {
        ProcessBuilder pb = new ProcessBuilder(properties.getPython(), "-m", "py_compile",
                file.toAbsolutePath().toString());
        final Map<String, String> env = pb.environment();
        env.clear();
        env.putAll(PythonProcessPolicy.whitelistedEnvironment());
        pb.redirectErrorStream(true);
        StringBuilder captured = new StringBuilder();
        try {
            Process process = pb.start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (captured.length() < 4000) {
                        captured.append(line).append('\n');
                    }
                }
            }
            boolean finished = process.waitFor(PY_COMPILE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
                deleteQuietly(file);
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "py_compile 超时（" + PY_COMPILE_TIMEOUT_SECONDS + "s），策略文件已回滚");
            }
            if (process.exitValue() != 0) {
                deleteQuietly(file);
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "策略文件语法校验失败 (py_compile): " + MiningRunExe.safe(captured.toString()));
            }
        } catch (BizException e) {
            throw e;
        } catch (IOException e) {
            deleteQuietly(file);
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "py_compile 进程启动失败（python 不可用？）: "
                            + MiningRunExe.safe(String.valueOf(e.getMessage())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            deleteQuietly(file);
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "py_compile 被中断，策略文件已回滚");
        }
    }

    // ─────────────────────────────────────────────── provenance SQL（V22 列面）

    /** provenance 查重（同 user + origin_run_id + candidate_signature；V22 部分唯一索引同谓词）。 */
    private Optional<CandidateRow> findByProvenance(long userId, String runId, String signature) {
        List<CandidateRow> hits = jdbc.query("""
                SELECT id, user_id, kind, name, source_id, config::text AS config,
                       metrics::text AS metrics, data_as_of, status, created_at, updated_at
                FROM research_candidates
                WHERE user_id = ? AND origin_run_id = ? AND candidate_signature = ?
                ORDER BY created_at DESC, id ASC
                LIMIT 1
                """, (rs, i) -> candidateRow(rs), userId, runId, signature);
        return hits.isEmpty() ? Optional.empty() : Optional.of(hits.getFirst());
    }

    /** 行映射（ResearchCandidateRepository 私有 mapper 的同款列面——仓库类无
     *  provenance 查询面且禁改既有文件，就地持有一份）。 */
    private static CandidateRow candidateRow(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        Date dataAsOf = rs.getDate("data_as_of");
        return new CandidateRow(rs.getString("id"), rs.getLong("user_id"), rs.getString("kind"),
                rs.getString("name"), rs.getString("source_id"), rs.getString("config"),
                rs.getString("metrics"), dataAsOf == null ? null : dataAsOf.toLocalDate(),
                rs.getString("status"),
                created == null ? null : created.toInstant(),
                updated == null ? null : updated.toInstant());
    }

    // ─────────────────────────────────────────────── 小工具

    /** Python 字面量 repr（dict 保持插入序；str 单引号/True/False/None/数值十进制）。 */
    static String pyRepr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean bool) {
            return bool ? "True" : "False";
        }
        if (value instanceof String text) {
            return pyReprString(text);
        }
        if (value instanceof Double d) {
            return Double.toString(d);   // 70.0 → "70.0"（与 Python repr 同形）
        }
        if (value instanceof Float f) {
            return Double.toString(f.doubleValue());
        }
        if (value instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(pyReprString(String.valueOf(entry.getKey())))
                        .append(": ")
                        .append(pyRepr(entry.getValue()));
            }
            return sb.append("}").toString();
        }
        if (value instanceof List<?> list) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(pyRepr(item));
            }
            return sb.append("]").toString();
        }
        return String.valueOf(value);   // Integer/Long 等十进制直书
    }

    /** Python str repr：单引号包裹 + 反斜杠/引号/控制字符转义（非 ASCII 保字面——
     *  产物以 UTF-8 落盘，Python3 源文件默认 UTF-8）。 */
    private static String pyReprString(String text) {
        StringBuilder sb = new StringBuilder("'");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '\'' -> sb.append("\\'");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\x%02x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('\'').toString();
    }

    /** Python %g 格式（6 位有效数字去尾零；TSP f"{weight:g}" 对齐——签名重算域）。 */
    static String pyGFormat(double value) {
        String formatted = String.format("%.6g", value).toLowerCase();
        int e = formatted.indexOf('e');
        String mantissa = e < 0 ? formatted : formatted.substring(0, e);
        String exponent = e < 0 ? "" : formatted.substring(e);
        if (mantissa.contains(".")) {
            mantissa = mantissa.replaceAll("0+$", "");
            if (mantissa.endsWith(".")) {
                mantissa = mantissa.substring(0, mantissa.length() - 1);
            }
        }
        return mantissa + exponent;
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("mining strategy rollback delete failed: {}", file, e);
        }
    }

    private static JsonNode parse(String json) {
        try {
            return json == null || json.isBlank()
                    ? MiningRunExe.JSON.createObjectNode()
                    : MiningRunExe.JSON.readTree(json);
        } catch (IOException e) {
            return MiningRunExe.JSON.createObjectNode();
        }
    }

    private static String text(JsonNode node, String key) {
        JsonNode value = node == null ? null : node.get(key);
        return value != null && !value.isNull() && value.isTextual() ? value.asText() : null;
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(MiningCandidatePromotionExe::str).toList();
    }

    private static List<String> jsonStringList(Object value) {
        if (!(value instanceof String raw) || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode parsed = MiningRunExe.JSON.readTree(raw);
            List<String> out = new ArrayList<>();
            if (parsed != null && parsed.isArray()) {
                parsed.forEach(item -> out.add(item.asText()));
            }
            return out;
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 有限浮点（NaN/Inf → null——产物读取侧已清洗，此处兜底定义/请求面数值）。 */
    private static Double dbl(Object value) {
        if (!(value instanceof Number number) || value instanceof Boolean) {
            return null;
        }
        double d = number.doubleValue();
        return Double.isFinite(d) ? d : null;
    }

    /** 有限整数（null/非有限 → null；四舍五入——valid_folds/oos_n_trades 面）。 */
    private static Integer intOf(Object value) {
        Double number = dbl(value);
        return number == null ? null : (int) Math.round(number);
    }

    private static String writeJson(Object value) {
        try {
            return MiningRunExe.JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("mining candidate payload serialization failed", e);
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
