package com.cosine.stock.app.decision;

import com.cosine.stock.app.ai.AnalysisReport;
import com.cosine.stock.infrastructure.storage.decision.DecisionSignalRepository;
import com.cosine.stock.infrastructure.storage.decision.DecisionSignalRepository.ActionTally;
import com.cosine.stock.infrastructure.storage.decision.DecisionSignalRepository.HorizonEval;
import com.cosine.stock.infrastructure.storage.decision.DecisionSignalRepository.SignalRow;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    private static final Set<String> VALID_ACTIONS = Set.of("buy", "watch", "sell");
    private static final Set<String> VALID_CONFIDENCE = Set.of("high", "medium", "low");

    private final DecisionSignalRepository repository;
    private final ParquetEnrichedRepository enriched;

    public DecisionSignalExe(DecisionSignalRepository repository,
                             ParquetEnrichedRepository enriched) {
        this.repository = repository;
        this.enriched = enriched;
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
        Integer score = card.score();
        if (score != null && (score < 0 || score > 100)) {
            score = null;   // 越界不夹幅造值
        }
        String confidence = card.confidence() == null ? null
                : card.confidence().toLowerCase();
        if (confidence != null && !VALID_CONFIDENCE.contains(confidence)) {
            confidence = null;
        }
        repository.insert(reportId, symbol, tradeDate, period, action, score, confidence,
                positiveOrNull(card.entryPrice()), positiveOrNull(card.stopPrice()),
                positiveOrNull(card.targetPrice1()), positiveOrNull(card.targetPrice2()));
        return true;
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
            Double close = closeOf(row.symbol(), targetDate);
            if (close == null) {
                continue;   // 该标的视野日无行情（停牌），视野留空不造值
            }
            double retPct = (close - baseClose) / baseClose * 100;
            Boolean hit = switch (row.action()) {
                case "buy" -> retPct > 0;
                case "sell" -> retPct < 0;
                default -> null;   // watch 无方向，不参与统计
            };
            repository.updateEval(row.id(), horizon,
                    new HorizonEval(close, round4(retPct), hit),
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
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Object.class);
        } catch (Exception e) {
            return null;   // 损坏 eval 串不阻断列表面
        }
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
