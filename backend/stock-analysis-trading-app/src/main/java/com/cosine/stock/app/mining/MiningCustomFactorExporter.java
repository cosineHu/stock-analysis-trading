package com.cosine.stock.app.mining;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.MiningErrors;
import com.cosine.stock.domain.factor.FactorLifecycle;
import com.cosine.stock.infrastructure.storage.factor.CustomFactorRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自定义/复合因子 → sidecar 注册表导出（票 M4.5-06①）：发起挖掘 run 前把当前
 * 用户 active 的 uf_/cf_（含引用链上的被引用因子）导出为 TSP store JSON 至
 * {@code DATA_DIR/user_data/custom_factors/}——worker {@code build_runtime} 启动期
 * {@code load_into_registry(data_dir)} 回读注册（scripts/sidecar/mining_worker.py
 * :194-202），不发起半配置 run（导出失败 fail-closed）。
 *
 * <p><b>TSP store 格式逐键对齐（external/tick-stock-panel backend/app/factors/
 * store.py + api/factors.py create 路径）</b>：custom =
 * {@code {id, kind, version, label, group, formula, description, direction,
 * status, created_at, updated_at}}；composite 同形但以 {@code members}（成员权重
 * 表 {factor_id: weight}）替换 formula（TSP composite 定义无 formula 键——
 * formula_text 由 to_spec 从 members 重推导）。文件名 = {@code definition["id"]}
 * （store.py save_one 语义），{@code load_into_registry → to_spec} 可原样回读。
 *
 * <p><b>票06 裁量声明（勘察裁决）</b>：
 * <ol>
 *   <li><b>JSON id = 用户面 slug</b>（uf_ 与 cf_ 前缀）而非注册表运行期 id——store.py
 *       CUSTOM_ID_PATTERN/COMPOSITE_ID_PATTERN 对 {@code u{userId}_} 前缀形态
 *       不匹配，运行期 id 进 id 键会被 to_spec 拒注册；运行期 id 仅存在于
 *       factor_names 归一入口（见下）。工单「文件名 = 运行期 id」与 store.py
 *       save_one（文件名 = definition["id"]）冲突，以 store.py 语义为准；多用户
 *       防撞由「导出前清空目录、每 run 全量重建」承载（load_all 读全部 *.json，
 *       目录内容 = 本 run 注册表面）。</li>
 *   <li><b>factor_names 归一</b>：本仓 Java 注册表以运行期 id
 *       （{@code u{userId}_{factorId}}，CustomFactorSpecs）暴露自定义因子，sidecar
 *       注册表以 slug 暴露——导出同时把请求 factor_names 中「本用户且已导出」的
 *       运行期 id 翻译为 slug（worker run_mining_runtime known_ids 门按注册表 id
 *       校验，不翻译则 run 必然 unknown mining factors 失败）；draft/他用户 id
 *       原样保留，交 worker known_ids 门 fail-closed。</li>
 *   <li><b>引用链双路</b>：composite 沿 members 键、custom 沿公式文本运行期 id
 *       词元（{@code u{digits}_(uf|cf)_*}）闭合；被引用因子无论 status 一并导出
 *       （TSP load_into_registry 全量注册、status 只联动 stability 元数据）。
 *       「被引用因子 owner 不同」情形在本仓数据面不可达——保存期
 *       requireOwnRefs 已拒跨用户引用，运行期遇到即视为数据损坏 fail-closed。</li>
 *   <li><b>继承的上游限制</b>：load_into_registry 对 custom 注册失败不延期重试
 *       （仅 composite 延期），custom→custom 链在文件名字母序不利（依赖名排在
 *       引用者之后）时注册失败——TSP 同源行为（vendored 原码不改），Java 注册表
 *       面不受影响；命中时 worker 告警跳过 → run 以 unknown factor 失败，
 *       fail-closed 可见。</li>
 *   <li><b>已知竞态（一期接受）</b>：导出在 submit 线程、launcher 全局信号量外
 *       执行，并发 submit 可能交错清写共享目录；worker 进程每 run 一次性读盘，
 *       交错窗口为 spawn 前后瞬间，后续票可把导出移入信号量临界区。</li>
 * </ol>
 *
 * <p>挂接点：{@link MiningRunExe#submit} 在 quota.acquire 之后、PG register 之前
 * 调用——失败经 submit 既有 catch(RuntimeException|Error) 回吐配额且不落 PG 行。
 */
@Component
public class MiningCustomFactorExporter {

    private static final Logger log = LoggerFactory.getLogger(MiningCustomFactorExporter.class);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Double>> MEMBERS_TYPE = new TypeReference<>() {
    };

    /** TSP store 目录（store.py _dir：data_dir/user_data/custom_factors）。 */
    private static final String[] STORE_DIR = {"user_data", "custom_factors"};

    /** 公式文本中自定义因子运行期 id 词元（u{digits}_(uf|cf)_slug；CustomFactorSpecs registryId 同构）。 */
    private static final Pattern RUNTIME_REF =
            Pattern.compile("\\bu(\\d+)_(uf_[a-z0-9_]{1,40}|cf_[a-z0-9_]{1,40})\\b");

    private final CustomFactorRepository repository;
    private final MiningDataPlane dataPlane;

    public MiningCustomFactorExporter(CustomFactorRepository repository, MiningDataPlane dataPlane) {
        this.repository = repository;
        this.dataPlane = dataPlane;
    }

    /**
     * 导出当前用户 active 自定义/复合因子（含引用链）到 sidecar store 目录，并把
     * 请求 factor_names 中本用户已导出因子的运行期 id 归一为用户面 slug。
     *
     * @param userId  请求用户（导出面只含该用户 PG 行——CustomFactorRepository.list
     *                用户隔离谓词）
     * @param request MiningRunExe.validated 产出的请求 Map（原位改写
     *                factor_names；其余键不动）
     * @return 导出清单（用户面 slug，依赖优先序）供日志/审计
     * @throws BizException PARAM_INVALID（members 权重表损坏/权重非有限值）、
     *                      DATA_UNAVAILABLE（引用链断裂/越权引用/IO 失败）——
     *                      消息经 {@link #safe(String)} 受限回显
     */
    public List<String> exportActive(long userId, Map<String, Object> request) {
        List<CustomFactorRepository.CustomFactorRow> rows = repository.list(userId);
        List<CustomFactorRepository.CustomFactorRow> exported = closure(rows, userId);
        Set<String> knownSlugs = new LinkedHashSet<>();
        rows.forEach(row -> knownSlugs.add(row.factorId()));

        Path dir = dataPlane.dataDir();
        for (String segment : STORE_DIR) {
            dir = dir.resolve(segment);
        }
        resetStoreDir(dir);
        Set<String> exportedSlugs = new LinkedHashSet<>();
        for (CustomFactorRepository.CustomFactorRow row : exported) {
            writeDefinition(dir, toDefinition(row, userId, knownSlugs), row);
            exportedSlugs.add(row.factorId());
        }
        normalizeFactorNames(request, userId, exportedSlugs);
        List<String> ids = exported.stream()
                .map(CustomFactorRepository.CustomFactorRow::factorId).toList();
        if (!ids.isEmpty()) {
            log.info("mining run custom factors exported for user {}: {}", userId, ids);
        }
        return ids;
    }

    // ─────────────────────────────────────────────── 引用链闭合（纯函数）

    /**
     * active 种子集 + 引用链闭包（依赖优先序）：composite 沿 members 键、custom
     * 沿公式运行期 id 词元扩展；visited 集防环（保存期已拒环，此处兜底 DB 直改）。
     * 断链/越权引用 fail-closed。
     */
    public static List<CustomFactorRepository.CustomFactorRow> closure(
            List<CustomFactorRepository.CustomFactorRow> rows, long userId) {        Map<String, CustomFactorRepository.CustomFactorRow> bySlug = new LinkedHashMap<>();
        rows.forEach(row -> bySlug.put(row.factorId(), row));
        Set<String> knownSlugs = bySlug.keySet();
        Map<String, CustomFactorRepository.CustomFactorRow> out = new LinkedHashMap<>();
        Deque<CustomFactorRepository.CustomFactorRow> queue = new ArrayDeque<>();
        rows.stream()
                .filter(row -> FactorLifecycle.ACTIVE.equals(row.status()))
                .forEach(queue::add);
        while (!queue.isEmpty()) {
            CustomFactorRepository.CustomFactorRow row = queue.poll();
            if (out.containsKey(row.factorId())) {
                continue;
            }
            out.put(row.factorId(), row);
            for (String ref : referencedSlugs(row, userId, knownSlugs)) {
                CustomFactorRepository.CustomFactorRow dep = bySlug.get(ref);
                if (dep != null && !out.containsKey(ref)) {
                    queue.add(dep);
                }
            }
        }
        return List.copyOf(out.values());
    }

    /** 单行引用的本用户因子 slug 集（builtin/基准列引用不产生导出面依赖）。 */
    private static Set<String> referencedSlugs(CustomFactorRepository.CustomFactorRow row,
                                               long userId, Set<String> knownSlugs) {
        Set<String> refs = new LinkedHashSet<>();
        if ("composite".equals(row.kind())) {
            for (String key : parseMembers(row.membersJson()).keySet()) {
                String ref = ownSlugOfMemberKey(key, userId, knownSlugs);
                if (ref != null) {
                    refs.add(ref);
                }
            }
            return refs;
        }
        Matcher matcher = RUNTIME_REF.matcher(row.formula() == null ? "" : row.formula());
        while (matcher.find()) {
            refs.add(ownSlugOfRuntimeRef(matcher.group(1), matcher.group(2), userId, knownSlugs));
        }
        return refs;
    }

    // ─────────────────────────────────────────────── TSP store 定义装配（纯函数）

    /**
     * 行 → TSP store 定义（api/factors.py create 路径逐键同序：id, kind, version,
     * label, group, formula|members, description, direction, status, created_at,
     * updated_at）。权重非有限值 fail-closed（NaN/Infinity 不入 JSON）。
     */
    public static Map<String, Object> toDefinition(CustomFactorRepository.CustomFactorRow row,
                                                   long userId, Set<String> knownSlugs) {
        LinkedHashMap<String, Object> def = new LinkedHashMap<>();
        def.put("id", row.factorId());
        def.put("kind", row.kind());
        def.put("version", row.version());
        def.put("label", row.label());
        def.put("group", row.group());
        if ("composite".equals(row.kind())) {
            LinkedHashMap<String, Double> members = new LinkedHashMap<>();
            for (Map.Entry<String, Double> e : parseMembers(row.membersJson()).entrySet()) {
                Double weight = e.getValue();
                if (weight == null || !Double.isFinite(weight)) {
                    throw new BizException(MiningErrors.PARAM_INVALID,
                            "成员权重必须为有限数字: " + safe(e.getKey()));
                }
                members.put(translateMemberKey(e.getKey(), userId, knownSlugs), weight);
            }
            def.put("members", members);
        } else {
            def.put("formula", translateFormula(row.formula(), userId, knownSlugs));
        }
        def.put("description", row.description() == null ? "" : row.description());
        def.put("direction", row.direction());
        def.put("status", row.status());
        def.put("created_at", isoSeconds(row.createdAt()));
        def.put("updated_at", isoSeconds(row.updatedAt()));
        return def;
    }

    /**
     * composite 成员键归一（PG 持久化形态 → 用户面 slug）：本用户运行期 id → slug；
     * 裸 slug（uf_/cf_ 形态）须为本用户已知因子；他用户运行期 id 拒止（越权/
     * 数据损坏，裁决见 {@link #ownSlugOfMemberKey}）；其余（内置因子 id/基准列）
     * 原样保留——sidecar 注册表同键可见。
     */
    public static String translateMemberKey(String key, long userId, Set<String> knownSlugs) {
        String ownSlug = ownSlugOfMemberKey(key, userId, knownSlugs);
        return ownSlug != null ? ownSlug : key;
    }

    /** 公式文本运行期 id 词元归一：本用户已知因子 → 用户面 slug；其余 fail-closed。 */
    public static String translateFormula(String formula, long userId, Set<String> knownSlugs) {
        if (formula == null || formula.isEmpty()) {
            return formula;
        }
        Matcher matcher = RUNTIME_REF.matcher(formula);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String slug = ownSlugOfRuntimeRef(matcher.group(1), matcher.group(2), userId, knownSlugs);
            matcher.appendReplacement(out, Matcher.quoteReplacement(slug));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    // ─────────────────────────────────────────────── factor_names 归一

    /**
     * 请求 factor_names 中「本用户且已导出」的运行期 id → 用户面 slug（原位改写，
     * List 不可变时整键替换）；未导出（draft/他用户/内置/基准列）原样——worker
     * known_ids 门 fail-closed 兜底。
     */
    private static void normalizeFactorNames(Map<String, Object> request, long userId,
                                             Set<String> exportedSlugs) {
        if (!(request.get("factor_names") instanceof List<?> names) || names.isEmpty()) {
            return;
        }
        List<String> normalized = names.stream().map(value -> {
            String id = String.valueOf(value);
            String prefix = "u" + userId + "_";
            if (id.startsWith(prefix) && exportedSlugs.contains(id.substring(prefix.length()))) {
                return id.substring(prefix.length());
            }
            return id;
        }).toList();
        if (!normalized.equals(names)) {
            request.put("factor_names", normalized);
        }
    }

    // ─────────────────────────────────────────────── 键解析（fail-closed 裁决）

    /**
     * 成员键 → 本用户 slug（不可导出的引用 fail-closed）；非自定义族引用（内置/
     * 基准列）返回 null。本用户前缀断链（knownSlugs 不含）→ DATA_UNAVAILABLE；
     * 裸 slug 未知同断链（uf_/cf_ 形态不可能是内置 id/基准列）；他用户运行期 id
     * 拒止（保存期 requireOwnRefs 已拒跨用户引用，出现即数据损坏）。
     */
    private static String ownSlugOfMemberKey(String key, long userId, Set<String> knownSlugs) {
        if (key == null || key.isEmpty()) {
            throw new BizException(MiningErrors.PARAM_INVALID, "composite 成员因子 id 不能为空");
        }
        String prefix = "u" + userId + "_";
        if (key.startsWith(prefix)) {
            String slug = key.substring(prefix.length());
            if (!knownSlugs.contains(slug)) {
                throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                        "composite 成员引用缺失: " + safe(key));
            }
            return slug;
        }
        if (key.matches("uf_[a-z0-9_]{1,40}") || key.matches("cf_[a-z0-9_]{1,40}")) {
            if (!knownSlugs.contains(key)) {
                throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                        "composite 成员引用缺失: " + safe(key));
            }
            return key;
        }
        if (key.matches("u\\d+_(uf|cf)_.*")) {
            throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                    "composite 成员引用不可导出因子: " + safe(key));
        }
        return null;
    }

    /**
     * 公式运行期 id 词元 → 本用户 slug；owner 非本人（保存期 requireOwnRefs 已拒，
     * 出现即数据损坏）或断链 → DATA_UNAVAILABLE。
     */
    private static String ownSlugOfRuntimeRef(String ownerDigits, String slug,
                                              long userId, Set<String> knownSlugs) {
        long owner;
        try {
            owner = Long.parseLong(ownerDigits);
        } catch (NumberFormatException e) {
            throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                    "公式引用因子属主非法: " + safe(ownerDigits + "_" + slug));
        }
        if (owner != userId || !knownSlugs.contains(slug)) {
            throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                    "公式引用不可导出因子: " + safe("u" + ownerDigits + "_" + slug));
        }
        return slug;
    }

    // ─────────────────────────────────────────────── 落盘

    /** 清空 store 目录内既有 *.json（每 run 全量重建——目录内容 = 本 run 注册表面）。 */
    private static void resetStoreDir(Path dir) {
        try {
            if (!Files.isDirectory(dir)) {
                return;
            }
            try (var files = Files.list(dir)) {
                for (Path file : files.toList()) {
                    if (file.getFileName().toString().endsWith(".json")) {
                        Files.deleteIfExists(file);
                    }
                }
            }
        } catch (Exception e) {
            throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                    "自定义因子导出目录清理失败: " + safe(String.valueOf(e.getMessage())));
        }
    }

    /** 定义写 {@code {id}.json}（UTF-8、缩进 2——store.py save_one 同形）。 */
    private void writeDefinition(Path dir, Map<String, Object> definition,
                                 CustomFactorRepository.CustomFactorRow row) {
        Path target = dir.resolve(row.factorId() + ".json");
        try {
            Files.createDirectories(dir);
            Files.writeString(target,
                    JSON.writerWithDefaultPrettyPrinter().writeValueAsString(definition),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new BizException(MiningErrors.DATA_UNAVAILABLE,
                    "自定义因子导出失败: " + safe(String.valueOf(e.getMessage())));
        }
    }

    /** members jsonb 文本 → 有序权重表（损坏 payload fail-closed——写侧已校验，读到即数据损坏）。 */
    private static Map<String, Double> parseMembers(String membersJson) {
        if (membersJson == null || membersJson.isBlank()) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "composite 成员权重表缺失（members 为空）");
        }
        try {
            Map<String, Double> members = JSON.readValue(membersJson, MEMBERS_TYPE);
            if (members == null || members.isEmpty()) {
                throw new BizException(MiningErrors.PARAM_INVALID,
                        "composite 成员权重表缺失（members 为空）");
            }
            return members;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(MiningErrors.PARAM_INVALID,
                    "composite 成员权重表不可解析: " + safe(String.valueOf(e.getMessage())));
        }
    }

    /** TSP store._now() 同形（秒精度无时区后缀；元数据键，store 回读不解析）。 */
    private static String isoSeconds(Instant instant) {
        return instant == null ? "" : DateTimeFormatter.ISO_LOCAL_DATE_TIME
                .format(instant.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                        .atZone(ZoneOffset.UTC));
    }

    /** 错误回显受限字符 + 截断（MiningRunExe.safe 同口径：防注入/防泄露/防超长放大）。 */
    static String safe(String raw) {
        if (raw == null) {
            return "null";
        }
        String filtered = raw.replaceAll("[^a-zA-Z0-9._\\-]", "");
        return filtered.length() <= 64 ? filtered : filtered.substring(0, 64);
    }
}
