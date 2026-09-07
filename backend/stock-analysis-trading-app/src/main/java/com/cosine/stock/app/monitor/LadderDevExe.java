package com.cosine.stock.app.monitor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.screener.LadderOfficialExe;
import com.cosine.stock.app.screener.ScreenerMarketView;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.MonitorErrors;
import com.cosine.stock.domain.market.LimitUpPoolEntry;
import com.cosine.stock.domain.monitor.MonitorRules;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyWindow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * monitor-rules dev 端点求值（票 M3-04）：POST /api/monitor-rules/test-ladder
 * （演练：不落库/不推送/不 SSE）与 /trigger-ladder（真实触发全链）。
 * 语义镜像 TSP app/api/monitor_rules.py test_ladder/trigger_ladder + 
 * strategy/monitor.py _evaluate_ladder（port-trace 同票登记），差异（均有据）：
 *
 * <ul>
 *   <li><b>求值对象 = 请求体中的单条 ladder 规则</b>（TSP 遍历存量规则全集）：
 *       完整 normalize + validate（fail-closed 400）但<b>不持久化</b>；
 *       非 ladder 类型 → 400；</li>
 *   <li><b>封单数据面 = 票02 LadderOfficialExe 官方池</b>（替代 TSP depth5
 *       五档封单——depth 面本仓未接入，spec Out of Scope）：涨停池
 *       seal_money（元）为封单额官方值；metric=sealed_vol 的比较值 =
 *       seal_money / (last_price × 100) 推导（手，官方量价算术、非臆造），
 *       last_price 缺失 → 封单数据缺失；官方池缺失（无密钥/3002/网络失败）→
 *       回退本地连板（enriched consecutive_limit_ups），本地无封单口径 →
 *       全部 not_triggered（reason=封单数据缺失，TSP「无封单数据安全降级」
 *       同语义）；direction=down（翘板）无跌停封单源 → 恒 not_triggered；</li>
 *   <li><b>命中判定</b>（TSP _evaluate_ladder 镜像）：封单值 &gt; 0 且
 *       ≤ threshold，仅 direction=up（炸板预警）可命中；down 门禁见上；消息格式
 *       逐字镜像（sealed_amount 万元口径 / sealed_vol 手口径）；</li>
 *   <li><b>候选集</b>：scope=symbols → 规则 symbols 全量（TSP 仅取首个的
 *       改良，契约 not_triggered 元素自带 symbol 字段）；scope=all → 封单
 *       数据面全集；scope=sector/watchlist_group 无求值面 → 400；</li>
 *   <li><b>trigger-ladder 真实全链</b>：命中事件经 {@link AlertEventPublisher}
 *       落库 + SSE + 外推（绕过 cooldown 强制触发，TSP 同语义——dev 端点
 *       无引擎态）；无命中 → 400（TSP「当前无 ladder 规则满足触发条件」）；
 *       同批事件 ts 逐条 +1ms（保证「按 ts 删单条」的记录身份语义）。</li>
 * </ul>
 */
@Component
public class LadderDevExe {

    /** not_triggered 条目护栏（scope=all × 大池面的响应放大防护；超出截断）。 */
    static final int MAX_NOT_TRIGGERED = 500;

    /**
     * 单次 trigger 命中数上限（同步外推线程占用防护：每事件经 NotifyDispatchExe
     * 同步投递，500 命中 × 10s 超时可钉满工作线程——上限对齐 seed 的 50）。
     */
    static final int MAX_TRIGGERED_PER_REQUEST = 50;

    static final String SOURCE_LADDER = "ladder";
    static final String TYPE_UP = "炸板预警";
    static final String TYPE_DOWN = "翘板预警";

    private final LadderOfficialExe ladderOfficial;
    private final ScreenerMarketView marketView;
    private final ParquetEnrichedRepository enrichedRepository;
    private final AlertEventPublisher publisher;
    private final UserContextResolver userContext;
    private final Clock clock;

    public LadderDevExe(LadderOfficialExe ladderOfficial,
                        ScreenerMarketView marketView,
                        ParquetEnrichedRepository enrichedRepository,
                        AlertEventPublisher publisher,
                        UserContextResolver userContext,
                        Clock clock) {
        this.ladderOfficial = ladderOfficial;
        this.marketView = marketView;
        this.enrichedRepository = enrichedRepository;
        this.publisher = publisher;
        this.userContext = userContext;
        this.clock = clock;
    }

    /** POST /api/monitor-rules/test-ladder：演练求值（零落库零推送零 SSE）。 */
    public Map<String, Object> testLadder(Map<String, Object> ruleBody) {
        Evaluation evaluation = evaluate(ruleBody);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("as_of", evaluation.asOf() == null ? null : evaluation.asOf().toString());
        body.put("sealed_count", evaluation.sealedCount());
        body.put("triggered", evaluation.triggered());
        body.put("not_triggered", evaluation.notTriggered());
        return body;
    }

    /** POST /api/monitor-rules/trigger-ladder：真实触发全链（落库+SSE+外推）。 */
    public Map<String, Object> triggerLadder(Map<String, Object> ruleBody) {
        Evaluation evaluation = evaluate(ruleBody);
        if (evaluation.triggered().isEmpty()) {
            throw devUnavailable("当前无 ladder 规则满足触发条件 (封单均 > 阈值)");
        }
        long userId = userContext.currentUserId();
        String username = userContext.currentUsername();
        long baseTs = clock.millis();
        // 单请求命中上限：截断后仍按实际发布数回（线程占用防护，超出部分不做）
        int hitLimit = Math.min(evaluation.triggered().size(), MAX_TRIGGERED_PER_REQUEST);
        List<Map<String, Object>> events = new ArrayList<>(hitLimit);
        List<Map<String, Object>> summary = new ArrayList<>(hitLimit);
        for (int i = 0; i < hitLimit; i++) {
            Map<String, Object> hit = evaluation.triggered().get(i);
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("ts", baseTs + i);   // 逐条 +1ms：按 ts 删单条的记录身份语义
            event.put("rule_id", hit.get("rule_id"));
            event.put("rule_name", hit.get("rule_name"));
            event.put("source", SOURCE_LADDER);
            event.put("type", hit.get("type"));
            event.put("symbol", hit.get("symbol"));
            event.put("name", hit.get("name"));
            event.put("message", hit.get("message"));
            event.put("price", hit.get("price"));
            event.put("change_pct", hit.get("change_pct"));
            event.put("signals", new ArrayList<>());
            event.put("severity", hit.get("severity"));
            event.put("conditions", new ArrayList<>());
            event.put("logic", "and");
            // ext 富化键（TSP 事件同带；AlertEvent [key: string] 位）
            event.put("sealed_value", hit.get("sealed_value"));
            event.put("sealed_metric", hit.get("sealed_metric"));
            publisher.publish(userId, username, event);
            events.add(event);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("symbol", hit.get("symbol"));
            row.put("name", hit.get("name"));
            row.put("message", hit.get("message"));
            summary.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("triggered", events.size());
        body.put("events", summary);
        return body;
    }

    // ------------------------------------------------------------ 求值

    /** 一次求值结果（test/trigger 共用；triggered/not_triggered 为契约形状 Map）。 */
    private record Evaluation(LocalDate asOf, int sealedCount,
                              List<Map<String, Object>> triggered,
                              List<Map<String, Object>> notTriggered) {
    }

    /** 官方池封单数据（symbol → 行；仅 seal_money > 0 的池成员具备封单口径）。 */
    private record SealData(double sealMoney, Double lastPrice, Double changePct, String name) {
    }

    private Evaluation evaluate(Map<String, Object> ruleBody) {
        // 完整 normalize + validate（不持久化；与保存面同一校验序）
        Map<String, Object> rule = MonitorRules.normalize(ruleBody == null ? Map.of() : ruleBody);
        MonitorRules.validate(rule);
        if (!"ladder".equals(rule.get("type"))) {
            throw MonitorErrors.ladderFieldInvalid(
                    "test/trigger-ladder 仅支持 ladder 类型规则: " + rule.get("type"));
        }
        validateDevRuleId(rule);

        LocalDate asOf = enrichedRepository.latestPartitionDate();
        if (asOf == null) {
            throw devUnavailable("无 enriched 数据");
        }
        String metric = String.valueOf(rule.get("metric"));
        double threshold = ((Number) rule.get("threshold")).doubleValue();
        boolean up = "up".equals(rule.get("direction"));

        // direction=down 门禁（审查收口）：跌停封单数据面未接入（跌停池端点不在
        // 票02 四族）——涨停池封单不得产出「翘板预警」（语义错位），恒全量
        // not_triggered 如实声明
        if (!up) {
            List<String> candidates = candidatesOf(rule, Map.of(), dayBars(asOf), false);
            List<Map<String, Object>> notTriggered = new ArrayList<>();
            for (String symbol : candidates) {
                if (notTriggered.size() < MAX_NOT_TRIGGERED) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("rule_id", textOf(rule.get("id"), null));
                    row.put("rule_name", rule.get("name"));
                    row.put("symbol", symbol);
                    row.put("metric", metric);
                    row.put("threshold", threshold);
                    row.put("current_value", null);
                    row.put("current_sealed_vol", null);
                    row.put("current_sealed_amount", null);
                    row.put("reason", "无跌停封单数据面 (跌停池端点未接入, direction=down 暂不可触发)");
                    notTriggered.add(row);
                }
            }
            return new Evaluation(asOf, 0, List.of(), notTriggered);
        }

        String warnLabel = TYPE_UP;

        // 封单数据面：官方涨停池（缺失 → 本地回退：无封单口径，全 not_triggered）
        Map<String, SealData> sealed = new TreeMap<>();
        boolean officialMode = false;
        var pools = ladderOfficial.pools(asOf);
        if (pools.isPresent()) {
            officialMode = true;
            for (LimitUpPoolEntry entry : pools.get().limitUps()) {
                if (entry.sealMoney() != null && entry.sealMoney() > 0) {
                    sealed.put(entry.thscode(), new SealData(entry.sealMoney(),
                            entry.lastPrice(), entry.changePct(), entry.name()));
                }
            }
        }
        Map<String, StrategyBar> bars = dayBars(asOf);

        // 候选集（scope 求值面）
        List<String> candidates = candidatesOf(rule, sealed, bars, officialMode);

        List<Map<String, Object>> triggered = new ArrayList<>();
        List<Map<String, Object>> notTriggered = new ArrayList<>();
        for (String symbol : candidates) {
            SealData data = sealed.get(symbol);
            Double currentSealedVol = null;
            Double currentSealedAmount = null;
            Double currentValue = null;
            if (data != null) {
                currentSealedAmount = data.sealMoney();
                if (data.lastPrice() != null && data.lastPrice() > 0) {
                    currentSealedVol = data.sealMoney() / (data.lastPrice() * 100);
                }
                currentValue = "sealed_amount".equals(metric) ? currentSealedAmount : currentSealedVol;
            }

            // 命中判定（TSP 镜像）：封单值 > 0 且 <= threshold
            if (currentValue != null && currentValue > 0 && currentValue <= threshold) {
                triggered.add(hitEvent(rule, warnLabel, symbol, metric, threshold,
                        currentValue, data, currentSealedVol, currentSealedAmount));
            } else if (notTriggered.size() < MAX_NOT_TRIGGERED) {
                notTriggered.add(notTriggeredRow(rule, symbol, metric, threshold,
                        currentValue, currentSealedVol, currentSealedAmount, officialMode));
            }
        }
        return new Evaluation(asOf, sealed.size(), triggered, notTriggered);
    }

    /** 命中事件（契约 triggered 元素形状，api.ts L3366-3381 逐键对齐）。 */
    private static Map<String, Object> hitEvent(Map<String, Object> rule, String warnLabel,
                                                String symbol, String metric, double threshold,
                                                double currentValue, SealData data,
                                                Double currentSealedVol, Double currentSealedAmount) {
        String message = sealedMessage(warnLabel, currentValue, threshold,
                "sealed_amount".equals(metric));
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("rule_id", textOf(rule.get("id"), null));
        hit.put("rule_name", rule.get("name"));
        hit.put("symbol", symbol);
        hit.put("name", data != null && data.name() != null ? data.name() : symbol);
        hit.put("type", warnLabel);
        hit.put("message", message);
        hit.put("severity", rule.get("severity"));
        hit.put("sealed_value", currentValue);
        hit.put("sealed_metric", metric);
        hit.put("current_sealed_vol", currentSealedVol);
        hit.put("current_sealed_amount", currentSealedAmount);
        // price/change_pct 随事件透传（官方池口径；缺失 null 保留）
        hit.put("price", data == null ? null : data.lastPrice());
        hit.put("change_pct", data == null ? null : data.changePct());
        return hit;
    }

    /** 未命中行（契约 not_triggered 元素形状 + TSP reason 文案逐字镜像）。 */
    private static Map<String, Object> notTriggeredRow(Map<String, Object> rule, String symbol,
                                                       String metric, double threshold,
                                                       Double currentValue, Double currentSealedVol,
                                                       Double currentSealedAmount, boolean officialMode) {
        String reason;
        if (currentValue == null) {
            reason = officialMode ? "封单数据缺失" : "封单数据缺失 (本地连板回退无封单口径)";
        } else if (currentValue <= 0) {
            reason = "封单为 0";
        } else {
            reason = String.format("封单 %,.0f > 阈值 %,.0f", currentValue, threshold);
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("rule_id", textOf(rule.get("id"), null));
        row.put("rule_name", rule.get("name"));
        row.put("symbol", symbol);
        row.put("metric", metric);
        row.put("threshold", threshold);
        row.put("current_value", currentValue);
        row.put("current_sealed_vol", currentSealedVol);
        row.put("current_sealed_amount", currentSealedAmount);
        row.put("reason", reason);
        return row;
    }

    /** 消息格式（TSP _evaluate_ladder 逐字镜像）：amount 万元口径 / vol 手口径。 */
    private static String sealedMessage(String warnLabel, double value, double threshold,
                                        boolean amountMetric) {
        String valueText;
        String thresholdText;
        if (amountMetric) {
            valueText = String.format("%.0f万元", value / 1e4);
            thresholdText = String.format("%.0f万元", threshold / 1e4);
        } else {
            valueText = String.format("%,.0f 手", value);
            thresholdText = String.format("%,.0f 手", threshold);
        }
        return warnLabel + " · 封单 " + valueText + " ≤ " + thresholdText;
    }

    /** 候选集（scope 求值面；sector/watchlist_group 无求值面 → 400）。 */
    private static List<String> candidatesOf(Map<String, Object> rule, Map<String, SealData> sealed,
                                             Map<String, StrategyBar> bars, boolean officialMode) {
        String scope = String.valueOf(rule.get("scope"));
        List<String> candidates = new ArrayList<>();
        switch (scope) {
            case "symbols" -> {
                Object raw = rule.get("symbols");
                if (raw instanceof List<?> symbols) {
                    for (Object item : symbols) {
                        if (item != null && !String.valueOf(item).isBlank()) {
                            candidates.add(String.valueOf(item));
                        }
                    }
                }
            }
            case "all" -> {
                // 官方模式候选 = 具备封单口径的池成员全集；本地回退候选 = 本地连板
                // 标的（进候选以如实声明「无封单口径」，而非静默为空）
                candidates.addAll(sealed.keySet());
                if (!officialMode) {
                    for (StrategyBar bar : bars.values()) {
                        if (bar.consecutiveLimitUps() > 0 && !candidates.contains(bar.symbol())) {
                            candidates.add(bar.symbol());
                        }
                    }
                }
            }
            default -> throw devUnavailable(
                    "test/trigger-ladder 仅支持 scope=symbols/all: " + scope);
        }
        return candidates;
    }

    /** dev 规则 id 形态校验：提供即须过 ID_RE（与保存面同 fail-closed）。 */
    private static void validateDevRuleId(Map<String, Object> rule) {
        Object raw = rule.get("id");
        String id = raw == null ? "" : String.valueOf(raw).trim();
        if (!id.isEmpty() && !MonitorRules.ID_RE.matcher(id).matches()) {
            throw MonitorErrors.idInvalid(id);
        }
    }

    /** as_of 日全标的 bar（ScreenerMarketQryExe.dayBars 同一条构造路径）。 */
    private Map<String, StrategyBar> dayBars(LocalDate day) {
        Map<String, List<StrategyBar>> windows = marketView.loadAllWindows(day);
        Map<String, StrategyBar> bars = new TreeMap<>();
        for (Map.Entry<String, List<StrategyBar>> entry : windows.entrySet()) {
            StrategyWindow window = ScreenerMarketView.prefixWindow(entry.getKey(), entry.getValue(), day);
            if (!window.isEmpty() && window.latest().date().equals(day)) {
                bars.put(entry.getKey(), window.latest());
            }
        }
        return bars;
    }

    private static String textOf(Object raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() ? fallback : text;
    }

    /** dev 求值数据面缺失/不适用（TSP HTTPException(400, ...) 同语义 400）。 */
    private static BizException devUnavailable(String reason) {
        return new BizException(MonitorErrors.DEV_EVAL_UNAVAILABLE, reason);
    }
}
