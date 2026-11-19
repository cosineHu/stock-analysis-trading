package com.cosine.stock.app.screener;

import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.screener.ScreenerHitEvalRepository;
import com.cosine.stock.infrastructure.storage.screener.ScreenerHitEvalRepository.HitEval;
import com.cosine.stock.infrastructure.storage.screener.ScreenerHitEvalRepository.HitStatRow;
import com.cosine.stock.infrastructure.storage.screener.ScreenerHitEvalRepository.PendingRow;
import com.cosine.stock.infrastructure.storage.screener.ScreenerRunRepository;
import com.cosine.stock.infrastructure.storage.screener.ScreenerRunRepository.ScreenerRunRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 选股命中回灌统计用例（M16-P3；DSA 吸收件1 的红线安全形态）。
 *
 * <p><b>做什么</b>：选股运行（screener_runs）的命中清单到期后逐 symbol × 视野
 * （{@value #HORIZON_LABEL}）对账——用 enriched 前复权收盘算前向收益，用指数
 * 同窗收盘算超额，方向命中 hit = 前向收益 &gt; 0（多头入场方向，decision_signals
 * 的 buy 判定同式）。结果落 {@code screener_hit_evals} 并聚合统计。
 *
 * <p><b>不做什么</b>（红线）：不自动校准、不加权、不回写选股/交易——统计如实
 * 呈现，权重与置信度保持人工口径。这是 DSA「信号到期回灌」理念的收窄吸收：
 * 只取「结果回灌统计面」，其自动权重自学习面明确不做。
 *
 * <p><b>样本不足如实</b>：统计行暴露 n（total）；无 done 行 → 空表不造 0 命中率。
 */
@Component
public class ScreenerHitEvalExe {

    private static final Logger log = LoggerFactory.getLogger(ScreenerHitEvalExe.class);

    /** 统计口径说明（对外诚实用）。 */
    public static final String DISCLAIMER =
            "命中统计为历史方向回灌（前向收益 > 0 记命中），仅呈现事实，不构成策略优劣评价或投资建议；"
                    + "样本不足时数据仅供参考。";

    /** 视野展示串（docs/前端共用）。 */
    public static final String HORIZON_LABEL = "1/3/5/10 交易日";

    /** 结算扫描的最少历史跨度（最大视野，保证最老视野已有前向数据）。 */
    private static final int MAX_HORIZON = 10;

    /** 对账用基准指数（与回测基准同源）。 */
    private static final String BENCHMARK_SYMBOL = "000001.SH";

    private final ScreenerRunRepository runs;
    private final ScreenerHitEvalRepository evals;
    private final ParquetEnrichedRepository enriched;
    private final ParquetKlineRepository indexKline;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ScreenerHitEvalExe(ScreenerRunRepository runs, ScreenerHitEvalRepository evals,
                              ParquetEnrichedRepository enriched,
                              @Qualifier("parquetIndexKlineRepository")
                              ParquetKlineRepository indexKline) {
        this.runs = runs;
        this.evals = evals;
        this.enriched = enriched;
        this.indexKline = indexKline;
    }

    /**
     * 结算一批：把 pending 行推进到 done / no_base。返回推进条数。
     *
     * @param userId  目标用户；null = 全量扫（盘后管道步用）
     * @param onlyAsOf 只结算该数据日的行；null = 全部 pending
     */
    public int settle(Long userId, LocalDate onlyAsOf) {
        List<LocalDate> datesAsc = enriched.partitionDatesDesc().stream().sorted().toList();
        if (datesAsc.isEmpty()) {
            return 0;
        }
        int progressed = 0;
        if (onlyAsOf != null) {
            progressed += settleDay(userId, onlyAsOf, datesAsc);
        } else {
            // 扫描面 = evals 表里真实存在 pending 的 as_of（不依赖 runs 是否被 trim）
            for (LocalDate day : pendingDays(userId)) {
                progressed += settleDay(userId, day, datesAsc);
            }
        }
        return progressed;
    }

    /** 从 screener_runs 造 pending 行（幂等：已存在的跳过）。返回新增条数。 */
    public int seed(Long userId, LocalDate onlyAsOf) {
        List<ScreenerRunRow> source;
        if (onlyAsOf == null) {
            source = recentRuns(userId);
        } else if (userId == null) {
            source = runs.forDayAllUsers(onlyAsOf);
        } else {
            source = runs.forDay(userId, onlyAsOf);
        }
        int seeded = 0;
        for (ScreenerRunRow run : source) {
            for (String symbol : hitSymbols(run.snapshotJson())) {
                Double baseClose = enrichedClose(symbol, run.asOf());
                for (int horizon : ScreenerHitEvalRepository.HORIZONS) {
                    if (evals.insertIfAbsent(run.userId(), run.strategyKey(), run.asOf(),
                            symbol, horizon, baseClose)) {
                        seeded++;
                    }
                }
            }
        }
        return seeded;
    }

    /** 统计读面：按策略 × 视野聚合（只统计 done 行，n 如实）。 */
    public Map<String, Object> stats(long userId, String strategyKey) {
        List<HitStatRow> rows = evals.tally(userId, strategyKey);
        List<Map<String, Object>> out = new ArrayList<>();
        for (HitStatRow r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("strategy_key", r.strategyKey());
            item.put("horizon", r.horizon());
            item.put("n", r.total());
            item.put("hits", r.hits());
            item.put("misses", r.misses());
            item.put("hit_rate", r.total() > 0 ? round4(r.hits() / (double) r.total()) : null);
            item.put("avg_ret_pct", r.avgRetPct() == null ? null : round4(r.avgRetPct()));
            item.put("avg_excess_pct", r.avgExcessPct() == null ? null : round4(r.avgExcessPct()));
            out.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stats", out);
        body.put("horizons", toList(ScreenerHitEvalRepository.HORIZONS));
        // ISO-8601 字符串而非 Instant——助手工具面用裸 ObjectMapper（无 JavaTimeModule），
        // Instant 直接序列化会抛 InvalidDefinitionException（M16 GUI 活体验证抓到）
        java.time.Instant settledAt = evals.latestSettledAt(userId);
        body.put("latest_settled_at", settledAt == null ? null : settledAt.toString());
        body.put("disclaimer", DISCLAIMER);
        return body;
    }

    // ── 内部 ─────────────────────────────────────────────────────────

    private int settleDay(Long userId, LocalDate asOf, List<LocalDate> datesAsc) {
        int progressed = 0;
        for (PendingRow row : evals.findPending(asOf)) {
            if (userId != null && row.userId() != userId) {
                continue;
            }
            if (settleOne(row, datesAsc)) {
                progressed++;
            }
        }
        return progressed;
    }

    /** 单行结算：基准日索引 → 视野日收盘 → 收益/超额/命中。 */
    private boolean settleOne(PendingRow row, List<LocalDate> datesAsc) {
        int baseIdx = indexOf(datesAsc, row.asOf());
        if (baseIdx < 0) {
            return false;   // 数据面尚无该日分区，下轮再试
        }
        Double baseClose = row.baseClose() != null ? row.baseClose()
                : enrichedClose(row.symbol(), datesAsc.get(baseIdx));
        if (baseClose == null) {
            evals.settle(row.id(), null, "no_base");
            return true;   // 终态：信号日无该标的收盘
        }
        int targetIdx = baseIdx + row.horizon();
        if (targetIdx >= datesAsc.size()) {
            return false;   // 视野未到
        }
        LocalDate targetDate = datesAsc.get(targetIdx);
        Double close = enrichedClose(row.symbol(), targetDate);
        if (close == null) {
            return false;   // 视野日停牌/无行情：留 pending 等数据补齐，不造值
        }
        double retPct = (close - baseClose) / baseClose * 100.0;
        Double benchBase = indexClose(BENCHMARK_SYMBOL, row.asOf());
        Double benchTarget = indexClose(BENCHMARK_SYMBOL, targetDate);
        Double excessPct = null;
        if (benchBase != null && benchBase > 0 && benchTarget != null) {
            double benchRet = (benchTarget - benchBase) / benchBase * 100.0;
            excessPct = retPct - benchRet;
        }
        evals.settle(row.id(), new HitEval(round4(close), round4(retPct), retPct > 0,
                excessPct == null ? null : round4(excessPct)), "done");
        return true;
    }

    /** 待结算数据日（evals 表中有 pending 行的 as_of，升序）。 */
    private TreeSet<LocalDate> pendingDays(Long userId) {
        TreeSet<LocalDate> days = new TreeSet<>();
        for (PendingRow row : evals.findPending(null)) {
            if (userId == null || row.userId() == userId) {
                days.add(row.asOf());
            }
        }
        return days;
    }

    /**
     * 该用户的最近运行（数据日倒序，封顶 200 日）。{@code userId == null} 时
     * 返回全量用户的运行行（盘后管道步用，行自带 userId 供逐行过滤）。
     */
    private List<ScreenerRunRow> recentRuns(Long userId) {
        List<ScreenerRunRow> out = new ArrayList<>();
        if (userId == null) {
            for (LocalDate day : runs.recentAsOfDaysAllUsers(200)) {
                for (ScreenerRunRow row : runs.forDayAllUsers(day)) {
                    out.add(row);
                }
            }
            return out;
        }
        for (LocalDate day : runs.recentAsOfDays(userId, 200)) {
            out.addAll(runs.forDay(userId, day));
        }
        return out;
    }

    /** 快照 rows 的 symbol 清单（坏 JSON/缺字段 → 空，不造）。 */
    private List<String> hitSymbols(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(snapshotJson);
            JsonNode rows = root.get("rows");
            if (rows == null || !rows.isArray()) {
                return List.of();
            }
            List<String> symbols = new ArrayList<>();
            for (JsonNode row : rows) {
                JsonNode symbol = row.get("symbol");
                if (symbol != null && !symbol.asText().isBlank()) {
                    symbols.add(symbol.asText());
                }
            }
            return symbols;
        } catch (Exception e) {
            log.warn("screener snapshot parse failed: {}", e.getMessage());
            return List.of();
        }
    }

    private Double enrichedClose(String symbol, LocalDate date) {
        if (date == null) {
            return null;
        }
        return enriched.readPartitionAll(date).stream()
                .filter(r -> r.symbol().equals(symbol))
                .findFirst()
                .map(r -> r.close())
                .orElse(null);
    }

    private Double indexClose(String symbol, LocalDate date) {
        if (date == null) {
            return null;
        }
        try {
            return indexKline.readDaily(symbol, date, date).stream()
                    .findFirst()
                    .map(r -> r.close())
                    .orElse(null);
        } catch (RuntimeException e) {
            return null;   // 指数分区缺失：超额如实 null（不造基准）
        }
    }

    private static int indexOf(List<LocalDate> datesAsc, LocalDate date) {
        int idx = java.util.Collections.binarySearch(datesAsc, date);
        if (idx >= 0) {
            return idx;
        }
        int insert = -idx - 1;
        return insert < datesAsc.size() ? insert : -1;   // 当日无分区 → 取其后首个
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static List<Integer> toList(int[] values) {
        List<Integer> out = new ArrayList<>(values.length);
        for (int v : values) {
            out.add(v);
        }
        return out;
    }
}
