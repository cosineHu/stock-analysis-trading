package com.cosine.stock.app.monitor;

import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.MonitorErrors;
import com.cosine.stock.domain.monitor.Lots;
import com.cosine.stock.domain.market.MarketSessions;

import com.cosine.stock.domain.monitor.MonitorRules;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetInstrumentsRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMarketIndicatorsRepository;
import com.cosine.stock.infrastructure.storage.monitor.LotRepository;
import com.cosine.stock.infrastructure.storage.monitor.MonitorRuleRepository;
import com.cosine.stock.infrastructure.storage.monitor.MonitorRuleRepository.MonitorRuleRow;
import com.cosine.stock.infrastructure.storage.watchlist.WatchlistRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * monitor-rules CRUD + seed 用例（票 M3-03，api-contract §2.7 端点族后端）。
 * 语义逐条镜像 TSP app/api/monitor_rules.py + strategy/monitor_rules.py
 * （port-trace 同票登记）：
 *
 * <ul>
 *   <li><b>校验序</b> = normalize（补缺省）→ validate（fail-closed 400，
 *       domain {@link MonitorRules}）；本票只做模型 + CRUD + options + seed，
 *       <b>不做评估引擎</b>（票05）；</li>
 *   <li><b>id 形态</b> = TSP ID_RE {@code ^[a-z0-9_]{1,40}$}：客户端提供
 *       （vendored 前端生成小写 id）或服务端 uuid hex 兜底；POST = upsert
 *       （同 id 覆盖并保留 created_at，TSP save_rule 同语义——vendored 编辑
 *       弹窗以同 id 复用 monitorRuleSave）；</li>
 *   <li><b>strategy_id 存在性</b>（TSP 经 strategy_engine.get → 400）与
 *       <b>watchlist_group 存在性</b>（TSP API 层 400）在保存时校验；</li>
 *   <li><b>per-user 规则数上限</b>（app.monitor.max-rules-per-user，默认 50，
 *       §9.5 引擎防风暴打底）：仅新建计数（upsert 更新不占额度），超限 400
 *       MONITOR-009；</li>
 *   <li><b>runtime_warning</b> 随保存/读取返回（domain 纯函数：sector/truth 条件
 *       数据面缺口，文案稳定可断言；票 M3-06 起 volume_delta 已接入引擎评估、
 *       静态声明撤销）+ 读取时动态检查：watchlist_group 绑定分组是否已删
 *       （TSP 同语义文案）与 market 类 M2 产物是否落盘（票06），动态告警优先于纯函数；</li>
 *   <li><b>seed 幂等语义</b>：固定演示 id（demo_monitor_*）→ upsert 覆盖，
 *       重复调用不产生重复行；generated = 本次写入的演示规则条数（恒为模板数）；
 *       演示规则计入上限，剩余容量不足整批拒绝（不产生部分写入）；</li>
 *   <li><b>用户隔离</b>：全部读写经 {@link UserContextResolver} 收敛，SQL 谓词
 *       携带 user_id；DELETE 未知/他人 id 一律 400 MONITOR-010（工单契约，偏离
 *       TSP 404）。</li>
 * </ul>
 */
@Component
public class MonitorRuleExe {

    /** 每用户规则数上限默认值（保守；§9.5 引擎单轮评估负载上界）。 */
    public static final int DEFAULT_MAX_RULES_PER_USER = 50;

    /** seed 演示规则 id 前缀（幂等键）。 */
    public static final String SEED_ID_PREFIX = "demo_monitor_";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> RULE_MAP = new TypeReference<>() {
    };

    /** 读取时动态告警（TSP watchlist.py 同文案）：绑定分组已删 → 规则暂停监控。 */
    static final String GROUP_DELETED_WARNING = "绑定的自选分组已删除, 规则已暂停监控, 编辑可重新选择";

    /**
     * market 类动态告警（票 M3-06）：M2 市场指标产物未落盘（盘后管道未产出）→
     * 规则当前不会评估触发。MonitorRules.runtimeWarning 为纯函数无产物访问，
     * 动态检查在 app 层读取/评估时进行（参照分组失效告警的动态 warning 模式）。
     */
    public static final String MARKET_PRODUCT_WARNING =
            "市场级指标产物未落盘 (盘后管道未产出), 市场规则当前不会评估触发";

    private final MonitorRuleRepository repository;
    private final LotRepository lotRepository;
    private final WatchlistRepository watchlistRepository;
    private final StrategyRegistry strategyRegistry;
    private final ParquetEnrichedRepository enrichedRepository;
    private final ParquetMarketIndicatorsRepository marketIndicatorRepository;
    private final UserContextResolver userContext;
    private final int maxRulesPerUser;

    @Autowired
    public MonitorRuleExe(MonitorRuleRepository repository,
                          LotRepository lotRepository,
                          WatchlistRepository watchlistRepository,
                          StrategyRegistry strategyRegistry,
                          ParquetEnrichedRepository enrichedRepository,
                          ParquetMarketIndicatorsRepository marketIndicatorRepository,
                          UserContextResolver userContext,
                          @Value("${app.monitor.max-rules-per-user:" + DEFAULT_MAX_RULES_PER_USER + "}")
                          int maxRulesPerUser) {
        this(repository, lotRepository, watchlistRepository, strategyRegistry,
                enrichedRepository, marketIndicatorRepository, userContext, maxRulesPerUser, null);
    }

    /** 全参构造（instruments 可空——空则 ETF 纠偏退化不启用，列表/保存语义不变）。 */
    public MonitorRuleExe(MonitorRuleRepository repository,
                          LotRepository lotRepository,
                          WatchlistRepository watchlistRepository,
                          StrategyRegistry strategyRegistry,
                          ParquetEnrichedRepository enrichedRepository,
                          ParquetMarketIndicatorsRepository marketIndicatorRepository,
                          UserContextResolver userContext,
                          int maxRulesPerUser,
                          ParquetInstrumentsRepository instruments) {
        this.repository = repository;
        this.lotRepository = lotRepository;
        this.watchlistRepository = watchlistRepository;
        this.strategyRegistry = strategyRegistry;
        this.enrichedRepository = enrichedRepository;
        this.marketIndicatorRepository = marketIndicatorRepository;
        this.userContext = userContext;
        this.maxRulesPerUser = Math.max(1, maxRulesPerUser);
        this.instruments = instruments;
    }

    private final ParquetInstrumentsRepository instruments;

    // ------------------------------------------------------------ 查询

    /** GET /api/monitor-rules：本人规则集（created_at 倒序，TSP 列表序）。 */
    public List<Map<String, Object>> list() {
        long userId = userContext.currentUserId();
        boolean marketReady = marketProductAvailable();   // 每次列表一次产物 IO（非逐规则）
        List<Map<String, Object>> out = new ArrayList<>();
        for (MonitorRuleRow row : repository.rules(userId)) {
            out.add(shape(row, userId, marketReady));
        }
        // ETF 纠偏读面应用（上游 _reconcile_index_asset_type 对偶）：纠正误存为
        // stock 的指数/ETF 规则（监控中心显示「个股」、引擎在股票轮评估永不命中）
        for (Map<String, Object> rule : out) {
            reconcileAssetType(rule);
        }
        return out;
    }

    /**
     * ETF/指数资产类型纠偏（上游 _reconcile_index_asset_type 逐条语义）：仅当规则
     * 存值 asset_type=stock、scope=symbols、symbols 非空且全部解析为同一非 stock
     * 类型（index/etf）时纠正；混合池/解析异常不动。解析源 = instruments 维表
     * type 列（本仓无 etf/index 独立集合缓存面）。
     */
    private void reconcileAssetType(Map<String, Object> rule) {
        if (instruments == null) {
            return;
        }
        if (!"stock".equals(rule.get("asset_type")) || !"symbols".equals(rule.get("scope"))) {
            return;
        }
        Object raw = rule.get("symbols");
        if (!(raw instanceof List<?> symbols) || symbols.isEmpty()) {
            return;
        }
        Set<String> types = new LinkedHashSet<>();
        for (Object item : symbols) {
            String symbol = item == null ? "" : String.valueOf(item);
            ParquetInstrumentsRepository
                    .InstrumentRow row = instruments.bySymbol(symbol).orElse(null);
            String type = row == null || row.type() == null || row.type().isBlank()
                    ? "stock" : row.type().strip().toLowerCase();
            types.add(type);
        }
        if (types.size() == 1) {
            String only = types.iterator().next();
            if ("index".equals(only) || "etf".equals(only)) {
                rule.put("asset_type", only);
            }
        }
    }

    /** 规则序列化体积护栏（单条 jsonb ≤ 64KB，防存储与响应放大）。 */
    public static final int MAX_RULE_JSON_BYTES = 65_536;

    /** POST /api/monitor-rules：建/改（upsert），返回规范化后的规则形状。 */
    public Map<String, Object> save(Map<String, Object> input) {
        // 服务端计算字段不入库（TSP pydantic 剥离同语义）：客户端回显陈旧
        // runtime_warning 会在读取面冒充假告警，created_at 以 DB 为准
        Map<String, Object> stripped = new LinkedHashMap<>(input == null ? Map.of() : input);
        stripped.remove("runtime_warning");
        stripped.remove("created_at");
        Map<String, Object> rule = MonitorRules.normalize(stripped);
        String id = resolveId(rule);
        rule.put("id", id);
        requireNotLotCustodied(userContext.currentUserId(), id, false);
        MonitorRules.validate(rule);
        reconcileAssetType(rule);   // ETF 纠偏存面应用（引擎读库内 json）

        long userId = userContext.currentUserId();
        // TSP 保存面校验：策略存在性（strategy_engine.get → 400）
        if ("strategy".equals(rule.get("type"))) {
            requireStrategy(String.valueOf(rule.get("strategy_id")));
        }
        // scope=watchlist_group 绑定的分组必须存在（TSP API 层 400）
        if ("watchlist_group".equals(rule.get("scope"))) {
            requireGroup(userId, String.valueOf(rule.get("group_id")));
        }
        // per-user 上限：仅新建计数（upsert 更新不占额度）
        if (repository.rule(userId, id).isEmpty()
                && repository.count(userId) >= maxRulesPerUser) {
            throw MonitorErrors.limitExceeded(maxRulesPerUser);
        }
        String json = writeJson(rule);
        if (json.length() > MAX_RULE_JSON_BYTES) {
            throw MonitorErrors.ruleTooLarge(MAX_RULE_JSON_BYTES);
        }
        repository.upsert(userId, id, json, booleanOf(rule.get("enabled")));
        return shape(repository.rule(userId, id).orElseThrow(), userId, marketProductAvailable());
    }

    /** DELETE /api/monitor-rules/{id}：删除本人规则；未知/他人 id → 400 MONITOR-010。 */
    public void delete(String ruleId) {
        if (ruleId == null || !MonitorRules.ID_RE.matcher(ruleId).matches()) {
            throw MonitorErrors.idInvalid(ruleId);
        }
        long userId = userContext.currentUserId();
        requireNotLotCustodied(userId, ruleId, true);
        if (repository.delete(userId, ruleId) == 0) {
            throw MonitorErrors.ruleNotFound(ruleId);
        }
    }

    /**
     * 批次托管保护（票 M3-08 承接票03 审查遗留；TSP monitor_rules.py save/delete
     * 对 {@code rule.lot_id} 非空规则回 409「该规则由持仓提醒页托管」同语义）。
     * 本仓 lot 派生规则为引擎每轮从 lots 表现读的<b>虚拟规则</b>（不落
     * monitor_rules 表），故判定面 = lot_{批次id}_p/_d 命名空间 × 该批次存活
     * （批次已删 → 命名空间释放，可正常建删）。批次不存在/他人批次一律放行
     * （他人批次 id 命名空间与本人不冲突——引擎只挂本人批次）。
     */
    private static final Pattern LOT_DERIVED_ID =
            Pattern.compile("^lot_(\\d+)(" + Lots.PRICE_RULE_SUFFIX + "|"
                    + Lots.DATE_RULE_SUFFIX + ")$");

    private void requireNotLotCustodied(long userId, String ruleId, boolean deleting) {
        Matcher matcher = LOT_DERIVED_ID.matcher(ruleId);
        if (matcher.matches()
                && lotRepository.lot(userId, Long.parseLong(matcher.group(1))).isPresent()) {
            throw MonitorErrors.lotCustodied(deleting);
        }
    }

    // ------------------------------------------------------------ seed

    /**
     * POST /api/monitor-rules/seed：生成演示规则（覆盖 signal/price/market/
     * strategy/ladder/date/volume_delta/sector 8 种 type × symbols/all/sector
     * scope 面；ladder 依赖 fuyao 官方池面、策略面/日历面/阈值面/盘快照差分面
     * （volume_delta，票06 引擎接入）均真实可评估，sector/truth 条件规则按
     * domain runtime_warning 语义如实声明）。返回写入条数（恒为模板数 9）。
     */
    public record SeedResult(int generated, List<String> ids, List<String> skipped) {
    }

    /**
     * POST /api/monitor-rules/seed：生成演示规则。返回 {generated, ids, skipped}
     * （上游 #490 死规则防护对偶）：策略型规则的 strategy_id 经注册表存在性检查，
     * 不存在的跳过并记入 skipped——不生成「列表显示已启用、运行时永不触发」的死规则。
     */
    public SeedResult seed() {
        long userId = userContext.currentUserId();
        List<Map<String, Object>> templates = seedTemplates();
        // 幂等 + 容量整批校验：已存在的演示 id 不重复计数，剩余容量不足整批拒绝
        long existingDemo = templates.stream()
                .filter(t -> repository.rule(userId, seedId(t)).isPresent())
                .count();
        if (repository.count(userId) + templates.size() - existingDemo > maxRulesPerUser) {
            throw MonitorErrors.limitExceeded(maxRulesPerUser);
        }
        List<String> ids = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Map<String, Object> template : templates) {
            Map<String, Object> rule = MonitorRules.normalize(template);
            String id = seedId(rule);
            // 策略可用性（#490）：strategy_id 不在注册表 → 跳过（不生成死规则）
            if ("strategy".equals(rule.get("type"))
                    && strategyRegistry.find(String.valueOf(rule.get("strategy_id"))).isEmpty()) {
                skipped.add(String.valueOf(rule.get("strategy_id")));
                continue;
            }
            rule.put("id", id);
            MonitorRules.validate(rule);
            reconcileAssetType(rule);
            repository.upsert(userId, id, writeJson(rule), true);
            ids.add(id);
        }
        return new SeedResult(ids.size(), ids, skipped);
    }

    /** 演示模板（normalize 前的骨架；id 由 {@link #seedId} 统一解析）。 */
    private static List<Map<String, Object>> seedTemplates() {
        List<Map<String, Object>> templates = new ArrayList<>();
        // 1. signal × symbols（truth 条件 → runtime_warning）
        templates.add(rule("demo_monitor_signal_mta", "个股信号 · 茅台放量突破", "signal",
                "symbols", List.of("600519.SH"),
                List.of(cond("signal_volume_surge", "truth", null),
                        cond("signal_n_day_high", "truth", null)),
                "or", "info", 3600, "茅台放量突破"));
        // 2. price × symbols（enriched 阈值面，真实可评估）
        templates.add(rule("demo_monitor_price_pingan", "价格 · 平安跌幅监控", "price",
                "symbols", List.of("000001.SZ"),
                List.of(cond("change_pct", "<", -0.03)),
                "or", "warn", 3600, "平安跌幅超 3%"));
        // 3. price × symbols（RSI 超卖）
        templates.add(rule("demo_monitor_price_byd_rsi", "价格 · 比亚迪RSI超卖", "price",
                "symbols", List.of("002594.SZ"),
                List.of(cond("rsi_14", "<", 30)),
                "and", "warn", 3600, "比亚迪 RSI 超卖"));
        // 4. market × all（truth 条件 → runtime_warning）
        templates.add(rule("demo_monitor_market_limit_up", "市场异动 · 全市场涨停", "market",
                "all", List.of(),
                List.of(cond("signal_limit_up", "truth", null)),
                "or", "critical", 3600, "全市场出现涨停"));
        // 5. strategy × all（策略面真实；strategy_id 必须在注册表内）
        Map<String, Object> strategy = rule("demo_monitor_strategy_trend", "策略监控 · 趋势突破",
                "strategy", "all", List.of(), List.of(), "and", "info", 3600, "趋势突破策略入场信号");
        strategy.put("strategy_id", "trend_breakout");
        strategy.put("direction", "entry");
        templates.add(strategy);
        // 6. ladder × symbols（fuyao 官方池面，真实可评估；封单额 ≤ 1000 万预警）
        Map<String, Object> ladder = rule("demo_monitor_ladder_mta_seal", "梯队 · 茅台封单预警", "ladder",
                "symbols", List.of("600519.SH"), List.of(), "and", "warn", 3600, "封单额走弱预警");
        ladder.put("metric", "sealed_amount");
        ladder.put("threshold", 10_000_000);
        ladder.put("direction", "up");
        templates.add(ladder);
        // 7. date × symbols（纯日历面；remind_date = 生成日 +7 天）
        Map<String, Object> date = rule("demo_monitor_date_reminder", "日期 · 解禁提醒", "date",
                "symbols", List.of("600519.SH"), List.of(), "and", "info", 86400, "解禁日提醒");
        // M60（M52 同款口径）：用户可见提醒日期北京时间口径
        date.put("remind_date", MarketSessions.cnToday().plusDays(7).toString());
        date.put("lead_days", 3);
        templates.add(date);
        // 8. volume_delta × all（盘快照差分面，票06 引擎真实评估；窗口默认 5 分钟）
        Map<String, Object> vd = rule("demo_monitor_vd_surge_all", "轮询放量 · 全市场", "volume_delta",
                "all", List.of(), List.of(), "and", "warn", 300, "单轮放量 9000 手");
        vd.put("metric", "volume");
        vd.put("threshold_volume", 9000);
        templates.add(vd);
        // 9. sector（板块面未接入 → runtime_warning；normalize 强制 scope=all）
        Map<String, Object> sector = rule("demo_monitor_sector_bank", "板块 · 银行异动", "sector",
                "all", List.of(), List.of(), "and", "warn", 3600, "银行板块异动");
        sector.put("sector_kind", "industry");
        sector.put("sector_targets", List.of(new LinkedHashMap<>(Map.of(
                "key", "881101", "kind", "industry", "name", "银行"))));
        sector.put("sector_trigger", "change_pct");
        sector.put("direction", "up");
        sector.put("threshold_pct", 2.0);
        templates.add(sector);
        return templates;
    }

    private static String seedId(Map<String, Object> template) {
        String id = String.valueOf(template.get("id"));
        if (!id.startsWith(SEED_ID_PREFIX) || !MonitorRules.ID_RE.matcher(id).matches()) {
            throw new IllegalStateException("seed template id must be " + SEED_ID_PREFIX + "*: " + id);
        }
        return id;
    }

    private static Map<String, Object> rule(String id, String name, String type, String scope,
                                            List<String> symbols, List<Map<String, Object>> conditions,
                                            String logic, String severity, int cooldown, String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("name", name);
        r.put("type", type);
        r.put("scope", scope);
        r.put("symbols", new ArrayList<>(symbols));
        r.put("conditions", new ArrayList<>(conditions));
        r.put("logic", logic);
        r.put("cooldown_seconds", cooldown);
        r.put("severity", severity);
        r.put("message", message);
        r.put("enabled", true);
        return r;
    }

    private static Map<String, Object> cond(String field, String op, Object value) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", field);
        c.put("op", op);
        c.put("value", value);
        return c;
    }

    // ------------------------------------------------------------ 形状

    /**
     * MonitorRule 契约出参形状：jsonb 完整形状 + created_at（DB 列，ISO 秒）+
     * runtime_warning（仅缺口规则带；分组绑定失效/market 产物缺位动态告警优先，
     * 静态数据面声明次之）。
     */
    private Map<String, Object> shape(MonitorRuleRow row, long userId, boolean marketReady) {
        Map<String, Object> rule = readJson(row.ruleJson());
        rule.put("id", row.id());
        rule.put("created_at", row.createdAt().truncatedTo(ChronoUnit.SECONDS).toString());
        runtimeWarningOf(rule, userId, marketReady).ifPresent(warning -> rule.put("runtime_warning", warning));
        return rule;
    }

    /**
     * 动态告警优先（分组失效 > 静态数据面缺口 > market 产物缺位）：
     * market 产物检查排在静态声明之后——带 truth 条件的 market 规则（如演示规则）
     * 静态声明已如实反映缺口，不因产物态翻转文案（票03 FlowTest 断言稳定性）。
     */
    private Optional<String> runtimeWarningOf(Map<String, Object> rule, long userId,
                                              boolean marketReady) {
        if ("watchlist_group".equals(rule.get("scope"))) {
            Long groupId = parseGroupId(rule.get("group_id"));
            if (groupId == null || watchlistRepository.group(userId, groupId).isEmpty()) {
                return Optional.of(GROUP_DELETED_WARNING);
            }
        }
        Optional<String> staticWarning = MonitorRules.runtimeWarning(rule);
        if (staticWarning.isPresent()) {
            return staticWarning;
        }
        if ("market".equals(String.valueOf(rule.get("type")).trim()) && !marketReady) {
            return Optional.of(MARKET_PRODUCT_WARNING);
        }
        return Optional.empty();
    }

    /** M2 市场指标产物可用性（最新 enriched 分区上有当日快照 → 可评估）。 */
    private boolean marketProductAvailable() {
        try {
            LocalDate asOf = enrichedRepository.latestPartitionDate();
            return asOf != null && marketIndicatorRepository.readLatest(asOf).isPresent();
        } catch (RuntimeException e) {
            return false;   // 存储故障按产物缺位声明（不静默冒充可用）
        }
    }

    // ------------------------------------------------------------ 内部

    /** id 解析：客户端提供须过 ID_RE（TSP 同校验），缺省/空白 → 服务端 uuid hex 兜底。 */
    private static String resolveId(Map<String, Object> rule) {
        Object raw = rule.get("id");
        String id = raw == null ? "" : String.valueOf(raw).trim();
        if (id.isEmpty()) {
            return UUID.randomUUID().toString().replace("-", "");
        }
        if (!MonitorRules.ID_RE.matcher(id).matches()) {
            throw MonitorErrors.idInvalid(id);
        }
        return id;
    }

    private void requireStrategy(String strategyId) {
        if (strategyRegistry.find(strategyId).isEmpty()) {
            throw MonitorErrors.strategyUnknown(strategyId);
        }
    }

    private void requireGroup(long userId, String groupId) {
        Long gid = parseGroupId(groupId);
        if (gid == null || watchlistRepository.group(userId, gid).isEmpty()) {
            throw MonitorErrors.groupUnknown(groupId);
        }
    }

    private static Long parseGroupId(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean booleanOf(Object raw) {
        return raw instanceof Boolean b && b;
    }

    private static String writeJson(Map<String, Object> rule) {
        try {
            return JSON.writeValueAsString(rule);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("monitor rule serialization failed", e);
        }
    }

    private static Map<String, Object> readJson(String json) {
        try {
            return JSON.readValue(json, RULE_MAP);
        } catch (Exception e) {
            throw new IllegalStateException("monitor rule deserialization failed", e);
        }
    }
}
