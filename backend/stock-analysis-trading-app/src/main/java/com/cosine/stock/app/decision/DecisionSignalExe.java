package com.cosine.stock.app.decision;

import com.cosine.stock.app.ai.AnalysisReport;
import com.cosine.stock.app.market.executor.MarketIndicatorsQryExe;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.infrastructure.storage.decision.DecisionSignalRepository;
import com.cosine.stock.infrastructure.storage.decision.DecisionSignalRepository.ActionTally;
import com.cosine.stock.infrastructure.storage.decision.DecisionSignalRepository.HorizonEval;
import com.cosine.stock.infrastructure.storage.decision.DecisionSignalRepository.SignalRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

/**
 * 决策信号闭环用例（候选票 03，吸收 spec .scratch/upstream-absorb-20260913/）：
 * <b>抽取</b>（M5 报告编排产物 → 校验落库）→ <b>前向归因</b>（1/3/5/10 交易日
 * enriched 前复权收 vs 基准收，方向命中 hit/miss；watch 无方向不参与）→
 * <b>Beta 先验权重</b>（per-action Beta(1,1) 后验均值线性映射 ±20% 夹幅）。
 *
 * <p>零编造约束：action 非 buy/watch/sell 的信号卡<b>整卡丢弃</b>不落库（LLM 幻觉
 * 面不得进统计）；score 越界置 null 不夹幅造值；四价缺失如实 null。评估基准 =
 * 基准交易日（trade_date 当日无分区则取其后首个交易日）的 enriched 前复权收；
 * 该标的无任何收盘 → no_base 终态（不参与统计，也不臆造收益）。
 */
@Component
public class DecisionSignalExe {

    /** Beta 先验（α=β=1 均匀先验）：后验均值 = (1+hits)/(2+n)。 */
    static final double BETA_ALPHA = 1.0;
    static final double BETA_BETA = 1.0;

    /** 权重夹幅：posteriorMean 0→0.8、0.5→1.0、1→1.2（DSA ±20% 语义）。 */
    static final double WEIGHT_FLOOR = 0.8;
    static final double WEIGHT_CEIL = 1.2;

    // ── 候选票04：decision-scale-v1 权威口径（DSA src/schemas/decision_scale.py 移植） ──

    /** 五档带版本（落库不建列，护栏语义锚定）。 */
    public static final String DECISION_SCALE_VERSION = "decision-scale-v1";

    /** 无资金流确认的买入夹分带（DSA _bound_hold_watch_sentiment_score 同值）。 */
    static final int CLAMP_FLOOR = 45;
    static final int CLAMP_CEIL = 59;

    /** 止损占位回填的保守档（基准收 -3%；显式标注 stop_backfilled，非编造）。 */
    static final double STOP_BACKFILL_RATIO = 0.97;

    // ── 候选票05：大盘上下文护栏（DSA daily_market_context_guardrail.py 移植） ──

    /** 大盘保守判定阈值（温度计 0-100；<45 = 本仓 overview 情绪带偏冷/冰点区间）。 */
    static final double CONSERVATIVE_TEMPERATURE = 45.0;

    /** 保守上下文下的评分上限（DSA _GUARDRAIL_SENTIMENT_SCORE 同值）。 */
    static final int CONSERVATIVE_SCORE_CAP = 52;

    /**
     * 保守文本标记（DSA _CONSERVATIVE_TEXT_MARKERS_ZH 裁剪版）：应用于报告
     * summary/dashboard 文本的风语调副判。**剔除「观望」**——DSA 该标记用于大盘
     * 日报自由文本，本仓报告中「观望」是合法动作高频词（signalDistribution watch
     * 桶），保留会导致几乎全部报告误判保守（语义污染）。
     */
    static final List<String> CONSERVATIVE_TEXT_MARKERS = List.of(
            "退潮", "高风险", "谨慎", "保守", "仓位上限", "仓位不超过", "轻仓");

    /**
     * 大盘上下文保守判定：①结构化主判——信号交易日 as-of 温度计 <45（本仓温度
     * 计 0-100 复合分，盘后管道产物）；②文本副判——报告 summary/情报面/风险面
     * 文本含保守标记。防注入围栏：标记表硬编码于代码侧、仅用于「判定」不执行
     * 文本内容（DSA negation lookback 不移植——本仓信号卡 action 是结构化字段，
     * 无「解析自由建议文本判断买入短语」的注入面）。
     */
    private boolean conservativeContext(String symbol, LocalDate tradeDate, AnalysisReport wire) {
        try {
            var asOf = marketIndicators.latestAsOf(tradeDate);
            if (asOf.isPresent() && asOf.get().indicators().temperature().score() != null
                    && asOf.get().indicators().temperature().score() < CONSERVATIVE_TEMPERATURE) {
                return true;
            }
        } catch (RuntimeException e) {
            // 温度计不可读 → 跳过结构化判据，文本副判照常
        }
        String haystack = (nz(wire.summary()) + " " + nz(wire.dashboard() == null
                ? null : wire.dashboard().intelligence()) + " " + nz(wire.dashboard() == null
                ? null : wire.dashboard().dataPerspective())).toLowerCase();
        for (String marker : CONSERVATIVE_TEXT_MARKERS) {
            if (haystack.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /**
     * score → 五档带 key（DSA CANONICAL_DECISION_SCALE）：80-100 strong_buy /
     * 60-79 buy / 40-59 watch / 20-39 reduce / 0-19 sell；score null → null。
     */
    static String decisionBandForScore(Integer score) {
        if (score == null) {
            return null;
        }
        if (score >= 80) return "strong_buy";
        if (score >= 60) return "buy";
        if (score >= 40) return "watch";
        if (score >= 20) return "reduce";
        return "sell";
    }

    private static final Set<String> VALID_ACTIONS = Set.of("buy", "watch", "sell");
    private static final Set<String> VALID_CONFIDENCE = Set.of("high", "medium", "low");

    private final DecisionSignalRepository repository;
    private final ParquetEnrichedRepository enriched;
    private final MarketIndicatorsQryExe marketIndicators;

    public DecisionSignalExe(DecisionSignalRepository repository,
                             ParquetEnrichedRepository enriched,
                             MarketIndicatorsQryExe marketIndicators) {
        this.repository = repository;
        this.enriched = enriched;
        this.marketIndicators = marketIndicators;
    }

    // ------------------------------------------------------------ 抽取

    /**
     * 报告编排成功后的信号抽取（ReportScheduler 落库后调用；尽力而为——抽取失败
     * 不影响报告本体）。校验通过的信号卡落 decision_signals（UNIQUE(report_id)
     * 幂等）；无信号卡/校验不过 → 静默跳过（不造信号）。
     *
     * @return 是否落库
     */
    public boolean extractFromReport(String reportId, String symbol, LocalDate tradeDate,
                                     String period, AnalysisReport wire) {
        if (repository.byReportId(reportId).isPresent()) {
            return false;   // 复用/重跑分支幂等
        }
        AnalysisReport.DecisionSignalCard card = wire.signal();
        if (card == null || card.action() == null) {
            return false;
        }
        String action = card.action().toLowerCase();
        if (!VALID_ACTIONS.contains(action)) {
            return false;   // 幻觉 action 整卡丢弃
        }
        Integer rawScore = card.score();
        if (rawScore != null && (rawScore < 0 || rawScore > 100)) {
            rawScore = null;   // 越界不夹幅造值
        }
        Integer score = rawScore;
        List<String> reasons = new ArrayList<>();

        // 护栏①（DSA 矛盾规则）：score 落方向档但 action=watch，且无护栏说明 → 记录矛盾
        String scale = decisionBandForScore(score);
        if (score != null && "watch".equals(action)
                && ("buy".equals(scale) || "strong_buy".equals(scale)
                || "reduce".equals(scale) || "sell".equals(scale))) {
            reasons.add("decision-scale-v1 矛盾：score 落 " + scale + " 档但 action=watch（降级原因未说明）");
        }

        // 护栏②（DSA _downgrade_buy_without_capital_flow 移植）：本仓个股资金流向全栈
        // 无源（详情页 fund_flow 诚实占位同事实）→ 买入缺资金面确认，评分夹 [45,59]
        // 保守化。偏差记录：DSA 同时把 action 降为 watch；本仓保留 buy 维持前向归因
        // 链可用（action 归 hit 统计），保守化由夹分等价承担，guardrail 如实留痕。
        if ("buy".equals(action) && score != null && score > CLAMP_CEIL) {
            reasons.add("资金流不可用，买入结论缺少资金面确认，评分 " + score + " 夹分至 "
                    + CLAMP_CEIL + "（decision-scale-v1 观望档）");
            score = Math.min(CLAMP_CEIL, Math.max(CLAMP_FLOOR, score));
            scale = decisionBandForScore(score);
        }

        String confidence = card.confidence() == null ? null
                : card.confidence().toLowerCase();
        if (confidence != null && !VALID_CONFIDENCE.contains(confidence)) {
            confidence = null;
        }

        // 护栏③（spec「占位回填，止损价必填」）：止损缺失按基准收 -3% 保守档回填，
        // stop_backfilled 显式标注——规则推导非模型编造。
        Double stop = positiveOrNull(card.stopPrice());
        boolean stopBackfilled = stop == null;
        if (stopBackfilled) {
            Double anchor = positiveOrNull(card.entryPrice());
            if (anchor == null) {
                anchor = baseCloseOf(symbol, tradeDate);
            }
            if (anchor != null) {
                stop = Math.round(anchor * STOP_BACKFILL_RATIO * 100.0) / 100.0;
                reasons.add(String.format("止损缺失，按锚定价 %.2f 的 -3%% 保守档回填（非模型给出）", anchor));
            }
        }

        // 护栏④（候选票05 大盘上下文）：保守上下文 + buy → 评分夹 ≤52、置信 high
        // 降 medium（DSA daily_market_context_buy_softened + confidence_capped 同值
        // 同语义；action 保留 buy 维持归因链——偏差同护栏②）。护栏链叠加取更严：
        // 资金流夹 59 → 大盘夹 52。
        String confidenceFinal = confidence;
        if ("buy".equals(action) && score != null && score > CONSERVATIVE_SCORE_CAP
                && conservativeContext(symbol, tradeDate, wire)) {
            String contextDesc;
            try {
                var asOf = marketIndicators.latestAsOf(tradeDate);
                contextDesc = asOf.isPresent() && asOf.get().indicators().temperature().score() != null
                        && asOf.get().indicators().temperature().score() < CONSERVATIVE_TEMPERATURE
                        ? String.format("温度计 %.1f", asOf.get().indicators().temperature().score())
                        : "文本风险语调";
            } catch (RuntimeException e) {
                contextDesc = "文本风险语调";
            }
            reasons.add("大盘环境偏谨慎/高风险（" + contextDesc + "），已软化激进买入建议：评分 "
                    + score + " 夹至 " + CONSERVATIVE_SCORE_CAP);
            score = CONSERVATIVE_SCORE_CAP;
            scale = decisionBandForScore(score);
            if ("high".equals(confidenceFinal)) {
                confidenceFinal = "medium";
            }
        }

        repository.insert(reportId, symbol, tradeDate, period, action, score, confidenceFinal,
                positiveOrNull(card.entryPrice()), stop,
                positiveOrNull(card.targetPrice1()), positiveOrNull(card.targetPrice2()),
                scale, rawScore,
                reasons.isEmpty() ? null : String.join("；", reasons),
                stopBackfilled);
        return true;
    }

    /** 基准交易日收盘（止损回填锚定用；无数据 → null 不回填）。 */
    private Double baseCloseOf(String symbol, LocalDate tradeDate) {
        List<LocalDate> datesAsc = enriched.partitionDatesDesc().stream().sorted().toList();
        int idx = -1;
        for (int i = 0; i < datesAsc.size(); i++) {
            if (!datesAsc.get(i).isBefore(tradeDate)) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return null;
        }
        return enriched.readPartitionAll(datesAsc.get(idx)).stream()
                .filter(r -> r.symbol().equals(symbol))
                .findFirst()
                .map(r -> r.close())
                .orElse(null);
    }

    // ------------------------------------------------------------ 前向归因

    /** 盘后评估全部待评估信号（M1 管道成功回调 / 手动端点触发）。 */
    public int evaluatePending() {
        List<SignalRow> pending = repository.findPending();
        if (pending.isEmpty()) {
            return 0;
        }
        List<LocalDate> datesAsc = enriched.partitionDatesDesc().stream()
                .sorted()
                .toList();
        int evaluated = 0;
        for (SignalRow row : pending) {
            if (evaluateOne(row, datesAsc)) {
                evaluated++;
            }
        }
        return evaluated;
    }

    /** 单信号评估：基准收 + 逐视野回填；返回是否有进展。 */
    private boolean evaluateOne(SignalRow row, List<LocalDate> datesAsc) {
        int baseIdx = baseIndex(datesAsc, row.tradeDate());
        if (baseIdx < 0) {
            return false;   // 尚无任何交易日分区覆盖（数据面未就绪，下轮再试）
        }
        LocalDate baseDate = datesAsc.get(baseIdx);
        Double baseClose = closeOf(row.symbol(), baseDate);
        if (baseClose == null) {
            repository.updateStatus(row.id(), "no_base");   // 终态：该标的基准日无收盘
            return true;
        }
        if (row.baseClose() == null) {
            repository.updateBaseClose(row.id(), baseClose);
        }
        boolean progress = false;
        int filled = 0;
        for (int horizon : DecisionSignalRepository.HORIZONS) {
            int targetIdx = baseIdx + horizon;
            if (targetIdx >= datesAsc.size()) {
                continue;   // 视野未到（交易日不足），保持 pending/partial
            }
            if (evalPresent(row, horizon)) {
                filled++;
                continue;
            }
            LocalDate targetDate = datesAsc.get(targetIdx);
            EnrichedRow bar = barOf(row.symbol(), targetDate);
            if (bar == null) {
                continue;   // 该标的视野日无行情（停牌），视野留空不造值
            }
            double retPct = (bar.close() - baseClose) / baseClose * 100;
            Boolean hit = switch (row.action()) {
                case "buy" -> retPct > 0;
                case "sell" -> retPct < 0;
                default -> null;   // watch 无方向，不参与统计
            };
            // [M18-P1] 四价触达扫描：buy 且 stop/target_1 在盘才启用（sell 四价语义
            // 未侦查不移植）；缺任一价 → 键缺如实（不造 false）
            Map<String, Object> fp = fourPriceEligible(row)
                    ? fourPriceBlock(row, datesAsc, baseIdx, targetIdx)
                    : null;
            repository.updateEval(row.id(), horizon,
                    new HorizonEval(bar.close(), round4(retPct), hit, fp),
                    statusAfterFill(filled + 1));
            progress = true;
            filled++;
        }
        if (filled == DecisionSignalRepository.HORIZONS.length
                && !"done".equals(row.evalStatus())) {
            repository.updateStatus(row.id(), "done");
        }
        return progress;
    }

    // ------------------------------------------------------------ Beta 统计

    /** per-action Beta 后验权重 + 原始计数（±20% 夹幅线性映射）。 */
    public Map<String, Object> stats() {
        List<ActionTally> tallies = repository.tallyByAction();
        List<Map<String, Object>> actions = new ArrayList<>();
        for (ActionTally t : tallies) {
            double posteriorMean = (BETA_ALPHA + t.hits()) / (BETA_ALPHA + BETA_BETA + t.hits() + t.misses());
            double weight = WEIGHT_FLOOR
                    + (WEIGHT_CEIL - WEIGHT_FLOOR) * posteriorMean;
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("action", t.action());
            a.put("hits", t.hits());
            a.put("misses", t.misses());
            a.put("sample", t.hits() + t.misses());
            a.put("posterior_mean", round4(posteriorMean));
            a.put("weight", round4(weight));
            actions.add(a);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("actions", actions);
        out.put("prior_alpha", BETA_ALPHA);
        out.put("prior_beta", BETA_BETA);
        out.put("weight_floor", WEIGHT_FLOOR);
        out.put("weight_ceil", WEIGHT_CEIL);
        out.put("four_price", fourPriceStats());
        return out;
    }

    /**
     * 四价触达统计（[M18-P2]）：done/partial 行 eval 四视野的 four_price 块聚合——
     * target1 触达率 / stop 触达率 / stop 先行占比 + 样本数。<b>纯计数呈现，不回流
     * Beta 权重</b>（荐股红线：事实统计不校准，V34 夹分护栏语义不受影响）。
     * sample=0（含信号面空转）→ rates 全 null 如实，不造 0%。
     */
    private Map<String, Object> fourPriceStats() {
        List<Map<String, Object>> blocks = repository.collectFourPrice();
        // [M25-P1] 防「空块/损坏块」把统计打 500：存储层已按 jsonb_typeof='object'
        // 过滤，这里再滤一次空 Map（Jackson 读 null/损坏 → Map.of() 的降级产物）。
        blocks = blocks.stream().filter(b -> b != null && !b.isEmpty()).toList();
        int sample = blocks.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sample", sample);
        if (sample == 0) {
            out.put("target1_touch_rate", null);
            out.put("stop_touch_rate", null);
            out.put("stop_first_ratio", null);
            return out;
        }
        int t1 = 0;
        int stop = 0;
        int stopFirst = 0;
        for (Map<String, Object> b : blocks) {
            if (Boolean.TRUE.equals(b.get("target1_hit"))) {
                t1++;
            }
            if (Boolean.TRUE.equals(b.get("stop_hit"))) {
                stop++;
                Object ft = b.get("first_touch");
                if ("stop".equals(ft) || "stop_then_target".equals(ft)) {
                    stopFirst++;
                }
            }
        }
        out.put("target1_touch_rate", round4((double) t1 / sample));
        out.put("stop_touch_rate", round4((double) stop / sample));
        out.put("stop_first_ratio", stop == 0 ? null : round4((double) stopFirst / stop));
        return out;
    }

    /** 列表面（前端信号库卡片）。 */
    public List<Map<String, Object>> listRecent(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (SignalRow row : repository.findRecent(limit)) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", row.id());
            s.put("report_id", row.reportId());
            s.put("symbol", row.symbol());
            s.put("trade_date", row.tradeDate().toString());
            s.put("period", row.period());
            s.put("action", row.action());
            s.put("score", row.score());
            s.put("confidence", row.confidence());
            s.put("entry_price", row.entryPrice());
            s.put("stop_price", row.stopPrice());
            s.put("target_price_1", row.targetPrice1());
            s.put("target_price_2", row.targetPrice2());
            s.put("base_close", row.baseClose());
            s.put("eval_status", row.evalStatus());
            s.put("eval_1d", jsonOrNull(row.eval1d()));
            s.put("eval_3d", jsonOrNull(row.eval3d()));
            s.put("eval_5d", jsonOrNull(row.eval5d()));
            s.put("eval_10d", jsonOrNull(row.eval10d()));
            s.put("scale", row.scale());
            s.put("raw_score", row.rawScore());
            s.put("guardrail_reason", row.guardrailReason());
            s.put("stop_backfilled", row.stopBackfilled());
            out.add(s);
        }
        return out;
    }

    // ------------------------------------------------------------- 内部

    /** 基准交易日下标：trade_date 当日命中或其后首个交易日；无覆盖 → -1。 */
    private static int baseIndex(List<LocalDate> datesAsc, LocalDate tradeDate) {
        for (int i = 0; i < datesAsc.size(); i++) {
            if (!datesAsc.get(i).isBefore(tradeDate)) {
                return i;
            }
        }
        return -1;
    }

    private Double closeOf(String symbol, LocalDate date) {
        return enriched.readPartitionAll(date).stream()
                .filter(r -> r.symbol().equals(symbol))
                .findFirst()
                .map(r -> r.close())
                .orElse(null);
    }

    /** 单标的单日 enriched 行（H/L/收一次取齐；无行情 → null）。 */
    private EnrichedRow barOf(String symbol, LocalDate date) {
        return enriched.readPartitionAll(date).stream()
                .filter(r -> r.symbol().equals(symbol))
                .findFirst()
                .orElse(null);
    }

    /**
     * 四价扫描门控：buy 且 entry/stop/target_1 三价齐在盘（target_2 缺只缺
     * target2 键不挡扫；entry 缺则区间覆盖无定义 → 不扫，不造 entry_touched=false）。
     */
    private static boolean fourPriceEligible(SignalRow row) {
        return "buy".equals(row.action())
                && row.entryPrice() != null
                && row.stopPrice() != null && row.targetPrice1() != null;
    }

    /** 窗口内单日区间极值（相对基准日的交易日偏移 1..N，用于触达日标注）。 */
    record DayHL(int dayOffset, double high, double low) {
    }

    /**
     * 四价触达判定（[M18-P1]，[基准+1, 视野日] 窗口；纯函数可单测）：
     * <ul>
     *   <li>{@code entry_touched}：任一日 low ≤ entry ≤ high（区间覆盖语义——DSA
     *       entry 是「建议介入价」，上破/回落皆算触达，不猜方向）；</li>
     *   <li>{@code stop_hit/stop_day}、{@code target1_hit/target1_day}、
     *       {@code target2_hit/target2_day}：low ≤ stop / high ≥ targetN（day =
     *       首个触达日相对基准日的交易日偏移）；</li>
     *   <li>{@code first_touch}：stop 与 target 首触先后——stop_day &lt; 首个 target 日
     *       → "stop_then_target"（风控先于盈利的关键区分）、&gt; → "target_then_stop"、
     *       == → "same_day"（日内先后不可知，零编造不猜）；单边触达 → "stop" /
     *       "target1" / "target2"；无触达 → 缺键。</li>
     * </ul>
     * 停牌日无 enriched 行 → 不入窗口序列（无价无事实）。
     */
    static Map<String, Object> fourPriceBlock(double entry, double stop, Double target1,
                                              Double target2, List<DayHL> window) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean entryTouched = false;
        Integer stopDay = null;
        Integer t1Day = null;
        Integer t2Day = null;
        for (DayHL d : window) {
            if (!entryTouched && d.low() <= entry && entry <= d.high()) {
                entryTouched = true;
            }
            if (stopDay == null && d.low() <= stop) {
                stopDay = d.dayOffset();
            }
            if (t1Day == null && target1 != null && d.high() >= target1) {
                t1Day = d.dayOffset();
            }
            if (t2Day == null && target2 != null && d.high() >= target2) {
                t2Day = d.dayOffset();
            }
        }
        out.put("entry_touched", entryTouched);
        if (stopDay != null) {
            out.put("stop_hit", true);
            out.put("stop_day", stopDay);
        }
        if (t1Day != null) {
            out.put("target1_hit", true);
            out.put("target1_day", t1Day);
        }
        if (t2Day != null) {
            out.put("target2_hit", true);
            out.put("target2_day", t2Day);
        }
        Integer targetFirst = minNonNull(t1Day, t2Day);
        if (stopDay != null && targetFirst != null) {
            out.put("first_touch", stopDay.compareTo(targetFirst) < 0 ? "stop_then_target"
                    : stopDay.compareTo(targetFirst) > 0 ? "target_then_stop" : "same_day");
        } else if (stopDay != null) {
            out.put("first_touch", "stop");
        } else if (t1Day != null) {
            out.put("first_touch", "target1");
        } else if (t2Day != null) {
            out.put("first_touch", "target2");
        }
        return out;
    }

    private static Integer minNonNull(Integer a, Integer b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.min(a, b);
    }

    /**
     * 四价扫描组装：窗口 [baseIdx+1, targetIdx] 逐日取该标的 H/L（停牌日跳过），
     * day offset 用交易日历绝对偏移（datesAsc 序位——停牌间隔不压缩口径）。
     */
    private Map<String, Object> fourPriceBlock(SignalRow row, List<LocalDate> datesAsc,
                                               int baseIdx, int targetIdx) {
        List<DayHL> window = new ArrayList<>();
        for (int i = baseIdx + 1; i <= targetIdx; i++) {
            EnrichedRow bar = barOf(row.symbol(), datesAsc.get(i));
            if (bar != null) {
                window.add(new DayHL(i - baseIdx, bar.high(), bar.low()));
            }
        }
        return fourPriceBlock(row.entryPrice(), row.stopPrice(),
                row.targetPrice1(), row.targetPrice2(), window);
    }

    private static boolean evalPresent(SignalRow row, int horizon) {
        return switch (horizon) {
            case 1 -> row.eval1d() != null;
            case 3 -> row.eval3d() != null;
            case 5 -> row.eval5d() != null;
            case 10 -> row.eval10d() != null;
            default -> false;
        };
    }

    private static String statusAfterFill(int filledCount) {
        return filledCount >= DecisionSignalRepository.HORIZONS.length ? "done" : "partial";
    }

    private static Double positiveOrNull(Double v) {
        return v != null && v > 0 ? v : null;
    }

    private static Object jsonOrNull(String json) {
        if (json == null) {
            return null;
        }
        try {
            return new ObjectMapper().readValue(json, Object.class);
        } catch (Exception e) {
            return null;   // 损坏 eval 串不阻断列表面
        }
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
