package com.cosine.stock.app.regime;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.backtest.LimitLockFlags;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.market.MarketSessions;

import com.cosine.stock.domain.regime.MarketPhase;
import com.cosine.stock.domain.regime.RegimeDayRow;
import com.cosine.stock.domain.regime.RegimeMath;
import com.cosine.stock.infrastructure.config.DataProperties;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 市场环境（regime）计算与查询面（REGIME 族真做；上游 services/
 * regime_builder.py + api/regime.py 的 Java 形态）。
 *
 * <p><b>聚合口径</b>（上游 _aggregate_daily 直移）：enriched 个股面板按日聚合
 * 涨跌家数/涨跌幅分布/涨跌停计数/断板/最高连板/成交额/MA20 上方占比，梯队指标
 * （首板/N 板宽度/非空档位/晋级率）由昨日连板数派生；4 维子分 + 五档状态经
 * {@link RegimeMath}，情绪周期阶段经 {@link MarketPhase} 全序重标（EMA 平滑 +
 * 持续性确认需要完整日序，单批算不出）。
 *
 * <p><b>指标预热</b>：区间模式在 start 前回看 {@value #WARMUP_DAYS} 个交易日分区
 * 计算 change_pct/ma20/断板旗标（聚合仍只落 [start, end]——上游 batch+warmup
 * 同语义：首正式日的前日值来自 warmup 末日而非空）；全量模式无预热需求。
 *
 * <p><b>诚实边界</b>（与上游的差异面，checkpoint §十三）：
 * <ul>
 *   <li>指数涨幅 index_pct：本仓无指数日K历史面 → 恒 0（上游 _load_index_pct
 *       失败即空 map 的 fail-open 同款；趋势维 0.50 权重取中性值，不伪造看多
 *       看空）；</li>
 *   <li>ST 剔除：上游默认剔除风险警示股，本仓无 instruments 名称面 → 不剔除
 *       （涨跌停宽度可能被 ST 略微抬高——上游注释已记录的同款偏差方向）；</li>
 *   <li>主线：recompute 不回填主线历史（concept/industry 成分面未接入，见
 *       REGIME-ML-001 拒面）；/phases 段的 top_mainlines 恒空表（上游无主线
 *       数据时同形）。</li>
 * </ul>
 *
 * <p>持久化：{@code {data.dir}/regime_history/history.json}（上游
 * regime_history/part.parquet 的 JSON 形态——日级行数以千计，单文件足够；
 * 原子写 + 进程内锁串行化）。recompute 单飞（并发 → 400「重算进行中」）。
 */
@Component
public class RegimeBuilderExe {

    private static final Logger log = LoggerFactory.getLogger(RegimeBuilderExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE =
            new TypeReference<>() {
            };
    static final int SCHEMA_VERSION = 1;
    /** 区间模式指标预热回看交易日分区数（ma20 需 20 交易日）。 */
    static final int WARMUP_DAYS = 20;

    private final ParquetEnrichedRepository enrichedRepository;
    private final DataProperties dataProperties;
    private final ReentrantLock recomputeLock = new ReentrantLock();

    public RegimeBuilderExe(ParquetEnrichedRepository enrichedRepository,
                            DataProperties dataProperties) {
        this.enrichedRepository = enrichedRepository;
        this.dataProperties = dataProperties;
    }

    // ── recompute ──

    /**
     * 重算 [start, end]（双端闭区间）环境时序并合并落档。start=null → 全量
     * （最早分区 ~ end）；end=null → 今天。返回 {ok, computed, phase_days,
     * mainline_rows=0}（上游 recompute 响应形状；mainline 恒 0 诚实标注）。
     */
    public Map<String, Object> recompute(LocalDate start, LocalDate end) {
        if (!recomputeLock.tryLock()) {
            throw new BizException("REGIME-RECOMPUTE-BUSY", "regime 重算进行中，请稍后再试");
        }
        try {
            // M60（M52 同款口径）：读端点缺省北京时间今日（UTC 容器差一天）
            LocalDate resolvedEnd = end != null ? end : MarketSessions.cnToday();
            List<LocalDate> partitions = new ArrayList<>(enrichedRepository.partitionDatesDesc());
            partitions.sort(LocalDate::compareTo);
            if (partitions.isEmpty()) {
                return recomputeResult(0, 0);
            }
            LocalDate resolvedStart = start != null ? start : partitions.getFirst();
            List<RegimeDayRow> fresh = computeRange(resolvedStart, resolvedEnd, partitions);
            // 合并：区间内旧行被重算行替换，区间外保留；按日排序
            Set<LocalDate> freshDates = new HashSet<>();
            List<Map<String, Object>> merged = new ArrayList<>();
            for (RegimeDayRow row : fresh) {
                freshDates.add(row.date());
                merged.add(toMap(row, null));
            }
            for (Map<String, Object> existing : loadRows()) {
                LocalDate date = LocalDate.parse(String.valueOf(existing.get("date")));
                if (!date.isBefore(resolvedStart) && !date.isAfter(resolvedEnd)) {
                    continue;   // 区间内：被重算行替换
                }
                merged.add(existing);
            }
            merged.sort(Comparator.comparing(m -> LocalDate.parse(String.valueOf(m.get("date")))));
            int phaseDays = relabelPhases(merged);
            persist(merged);
            return recomputeResult(fresh.size(), phaseDays);
        } finally {
            recomputeLock.unlock();
        }
    }

    private static Map<String, Object> recomputeResult(int computed, int phaseDays) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("computed", computed);
        out.put("phase_days", phaseDays);
        out.put("mainline_rows", 0);
        return out;
    }

    // ── 查询 ──

    /** GET /history：{rows, total}；未传 start/end 时取最近 limit 日（上游同语义）。 */
    public Map<String, Object> historyQuery(LocalDate start, LocalDate end, int limit) {
        List<Map<String, Object>> rows = filterRange(loadRows(), start, end);
        if (start == null && end == null) {
            // 「最近 N 天」模式：按日倒序截断后保持升序回填（上游同语义）
            int from = Math.max(0, rows.size() - limit);
            rows = new ArrayList<>(rows.subList(from, rows.size()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", rows);
        out.put("total", rows.size());
        return out;
    }

    /** GET /states：最近 days 日的状态分布 {distribution, days}（count 降序）。 */
    public Map<String, Object> statesQuery(int days) {
        List<Map<String, Object>> all = loadRows();
        List<Map<String, Object>> rows =
                all.subList(Math.max(0, all.size() - days), all.size());
        int total = rows.size();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            counts.merge(String.valueOf(row.get("state")), 1L, Long::sum);
        }
        List<Map<String, Object>> distribution = counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(e -> RegimeMath.distributionRow(e.getKey(), e.getValue(), total))
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("distribution", distribution);
        out.put("days", rows.size());
        return out;
    }

    /** GET /latest：{row: 最新一日|null}（空历史诚实 null——上游同形）。 */
    public Map<String, Object> latestQuery() {
        List<Map<String, Object>> rows = loadRows();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("row", rows.isEmpty() ? null : rows.getLast());
        return out;
    }

    /**
     * GET /phases：情绪周期阶段段列表（连续同阶段合段 + 段内均值指标）。
     * top_mainlines 恒空表（主线面未接入——上游无主线数据时同形）。
     * phase 列缺失（旧 schema 未重算）→ 空段列表（上游同语义）。
     */
    public Map<String, Object> phasesQuery(LocalDate start, LocalDate end) {
        List<Map<String, Object>> rows = filterRange(loadRows(), start, end);
        List<Map<String, Object>> segments = new ArrayList<>();
        SegAcc acc = null;
        for (Map<String, Object> row : rows) {
            Object phaseValue = row.get("phase");
            if (phaseValue == null) {
                continue;   // 未重标行不进段（上游 phase 列缺失同语义）
            }
            String phase = String.valueOf(phaseValue);
            String date = String.valueOf(row.get("date"));
            if (acc == null || !acc.phase.equals(phase)) {
                if (acc != null) {
                    segments.add(acc.finalizeSeg());
                }
                acc = new SegAcc(phase, date);
            }
            acc.end = date;
            acc.days++;
            acc.height += num(row.get("max_consecutive"));
            acc.firstBoard += num(row.get("first_board"));
            acc.ge2 += num(row.get("ge2_count"));
            acc.seal += num(row.get("seal_rate"));
            if (row.get("promo_rate") != null) {
                acc.promoSum += num(row.get("promo_rate"));
                acc.promoN++;
            }
        }
        if (acc != null) {
            segments.add(acc.finalizeSeg());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("segments", segments);
        out.put("total", segments.size());
        return out;
    }

    /** 段累积器（连续同 phase 行聚合；finalize 出上游段键集）。 */
    private static final class SegAcc {
        final String phase;
        String end;
        int days;
        double height;
        double firstBoard;
        double ge2;
        double seal;
        double promoSum;
        int promoN;

        SegAcc(String phase, String start) {
            this.phase = phase;
            this.end = start;
            this.start = start;
        }

        final String start;

        Map<String, Object> finalizeSeg() {
            Map<String, Object> seg = new LinkedHashMap<>();
            seg.put("phase", phase);
            seg.put("label", MarketPhase.phaseLabel(phase));
            seg.put("start", start);
            seg.put("end", end);
            seg.put("days", days);
            seg.put("avg_height", round(days > 0 ? height / days : 0, 1));
            seg.put("avg_first_board", round(days > 0 ? firstBoard / days : 0, 1));
            seg.put("avg_ge2", round(days > 0 ? ge2 / days : 0, 1));
            seg.put("avg_promo", promoN > 0 ? round(promoSum / promoN, 3) : null);
            seg.put("avg_seal_rate", round(days > 0 ? seal / days : 0, 3));
            seg.put("top_mainlines", List.of());   // 主线面未接入（诚实空表）
            return seg;
        }

        private static double round(double value, int digits) {
            double scale = Math.pow(10, digits);
            return Math.round(value * scale) / scale;
        }
    }

    // ── 内部：区间聚合 ──

    /**
     * 平铺行（含预热段）：聚合只取 formal 行；change_pct/ma20/prev_* 由
     * per-symbol 全序派生（预热段保证首正式日的「昨日」值在位）。
     */
    private record Flat(LocalDate date, String symbol, double close, double rawClose,
                        double amount, Double changePct, Double ma20, int streak,
                        int prevStreak, boolean formal, boolean prevLimitUp) {
    }

    private List<RegimeDayRow> computeRange(LocalDate start, LocalDate end,
                                            List<LocalDate> partitions) {
        List<LocalDate> ascending = partitions.stream().filter(d -> !d.isAfter(end)).toList();
        int firstFormal = 0;
        while (firstFormal < ascending.size() && ascending.get(firstFormal).isBefore(start)) {
            firstFormal++;
        }
        int from = Math.max(0, firstFormal - WARMUP_DAYS);
        List<LocalDate> scan = ascending.subList(from, ascending.size());
        // 正式区间 = scan 内自 firstFormal 起的子列（scan 相对索引 = firstFormal - from）
        Set<LocalDate> formalSet = new HashSet<>(
                scan.subList(firstFormal - from, scan.size()));

        Map<String, Map<LocalDate, EnrichedRow>> grid = new HashMap<>();
        for (LocalDate date : scan) {
            for (EnrichedRow row : enrichedRepository.readPartitionAll(date)) {
                grid.computeIfAbsent(row.symbol(), k -> new TreeMap<>()).put(date, row);
            }
        }

        // per-symbol 全序派生 → 平铺（date, symbol) 升序
        List<Flat> flats = new ArrayList<>();
        for (Map.Entry<String, Map<LocalDate, EnrichedRow>> entry : grid.entrySet()) {
            String symbol = entry.getKey();
            List<Map.Entry<LocalDate, EnrichedRow>> series =
                    new ArrayList<>(entry.getValue().entrySet());
            double prevClose = 0;
            boolean hasPrev = false;
            int prevStreak = -1;
            List<Double> closes = new ArrayList<>();
            for (Map.Entry<LocalDate, EnrichedRow> e : series) {
                EnrichedRow row = e.getValue();
                double close = row.close();
                closes.add(close);
                Double changePct = hasPrev ? close / prevClose - 1.0 : null;
                Double ma20 = null;
                if (closes.size() >= 20) {
                    double sum = 0;
                    for (int k = closes.size() - 20; k < closes.size(); k++) {
                        sum += closes.get(k);
                    }
                    ma20 = sum / 20.0;
                }
                int streak = (int) row.consecutiveLimitUps();
                flats.add(new Flat(e.getKey(), symbol, close, row.rawClose(),
                        row.amount() == null ? 0.0 : row.amount(), changePct, ma20,
                        streak, prevStreak, formalSet.contains(e.getKey()), false));
                prevClose = close;
                hasPrev = true;
                prevStreak = streak;
            }
        }
        // 涨跌停旗标（与回测矩阵同一 LimitLockFlags 口径；无名称面 → 非 ST 退化）
        List<String> symbols = new ArrayList<>();
        List<LocalDate> dates = new ArrayList<>();
        List<String> names = new ArrayList<>();
        double[] closesArr = new double[flats.size()];
        double[] rawsArr = new double[flats.size()];
        for (int i = 0; i < flats.size(); i++) {
            Flat f = flats.get(i);
            symbols.add(f.symbol());
            dates.add(f.date());
            names.add(null);
            closesArr[i] = f.close();
            rawsArr[i] = f.rawClose();
        }
        LimitLockFlags flags = LimitLockFlags.compute(symbols, dates, closesArr, rawsArr, names);
        boolean[] limitUp = flags.limitUp();
        boolean[] limitDown = flags.limitDown();   // 访问器防御拷贝一次（O(n²) 规避）
        // 断板的「昨日涨停」：平铺序内同标的前一行旗标（date-major 序 = 每标的
        // 行序即时间序）；首观测无昨日 → false（与 change_pct 首行 null 同纪律）
        boolean[] prevLimitUp = new boolean[flats.size()];
        Map<String, Integer> lastIdx = new HashMap<>();
        for (int i = 0; i < flats.size(); i++) {
            Integer last = lastIdx.get(flats.get(i).symbol());
            prevLimitUp[i] = last != null && limitUp[last];
            lastIdx.put(flats.get(i).symbol(), i);
        }

        // 按日聚合（仅 formal 行）
        Map<LocalDate, Agg> byDate = new TreeMap<>();
        for (int i = 0; i < flats.size(); i++) {
            Flat f = flats.get(i);
            if (!f.formal()) {
                continue;
            }
            Agg agg = byDate.computeIfAbsent(f.date(), k -> new Agg());
            boolean upFlag = limitUp[i];
            boolean downFlag = limitDown[i];
            agg.rows++;
            if (f.changePct() != null) {
                agg.pcts.add(f.changePct());
                if (f.changePct() > 0) {
                    agg.up++;
                } else if (f.changePct() < 0) {
                    agg.down++;
                }
                if (f.changePct() >= 0.03) {
                    agg.strongUp++;
                }
                if (f.changePct() <= -0.03) {
                    agg.strongDown++;
                }
            }
            if (upFlag) {
                agg.limitUp++;
            }
            if (downFlag) {
                agg.limitDown++;
            }
            if (prevLimitUp[i] && !upFlag) {
                agg.broken++;
            }
            agg.maxConsecutive = Math.max(agg.maxConsecutive, f.streak());
            agg.totalAmount += f.amount();
            if (f.ma20() != null && f.ma20() > 0) {
                agg.ma20Valid++;
                if (f.close() > f.ma20()) {
                    agg.ma20Above++;
                }
            }
            if (f.streak() == 1) {
                agg.firstBoard++;
            }
            if (f.streak() >= 2) {
                agg.ge2++;
                agg.rungs.add(f.streak());
            }
            if (f.streak() >= 3) {
                agg.ge3++;
            }
            if (f.streak() >= 5) {
                agg.ge5++;
            }
            if (f.prevStreak() >= 1) {
                agg.promoPool++;
                if (f.streak() == f.prevStreak() + 1) {
                    agg.promoOk++;
                }
            }
        }
        return classify(byDate);
    }

    /** 日聚合 → 评分成型（RegimeMath 4 维 + 五档；phase 留待全序重标）。 */
    private List<RegimeDayRow> classify(Map<LocalDate, Agg> byDate) {
        List<RegimeDayRow> rows = new ArrayList<>();
        for (Map.Entry<LocalDate, Agg> entry : byDate.entrySet()) {
            Agg agg = entry.getValue();
            double upPct = agg.rows > 0 ? agg.up / (double) agg.rows * 100 : 0.0;
            double strongUpPct = agg.rows > 0 ? agg.strongUp / (double) agg.rows * 100 : 0.0;
            double strongDownPct = agg.rows > 0 ? agg.strongDown / (double) agg.rows * 100 : 0.0;
            double avgPct = agg.pcts.isEmpty() ? 0.0
                    : agg.pcts.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double medianPct = median(agg.pcts);
            double sealRate = (agg.limitUp + agg.broken) > 0
                    ? agg.limitUp / (double) (agg.limitUp + agg.broken) : 0.5;
            double ma20Above = agg.ma20Valid > 0 ? agg.ma20Above / (double) agg.ma20Valid : 0.0;
            RegimeMath.DailyMetrics metrics = new RegimeMath.DailyMetrics(
                    upPct, avgPct, medianPct, strongUpPct, strongDownPct,
                    agg.limitUp, sealRate, agg.maxConsecutive, 0.0, ma20Above);
            RegimeMath.StateScore classified = RegimeMath.classifyState(metrics);
            RegimeMath.SubScores sub = RegimeMath.computeSubScores(metrics);
            MarketPhase.LadderRow ladder = MarketPhase.finalizeLadder(
                    new MarketPhase.LadderCounts(agg.firstBoard, agg.ge2, agg.ge3, agg.ge5,
                            agg.rungs.size(), agg.maxConsecutive, agg.promoPool, agg.promoOk));
            double downPct = agg.rows > 0 ? agg.down / (double) agg.rows * 100 : 0.0;
            double upRatio = agg.down > 0 ? agg.up / (double) agg.down
                    : (agg.up > 0 ? agg.up : 1.0);
            rows.add(new RegimeDayRow(entry.getKey(), classified.state(), classified.score(),
                    agg.limitUp, agg.limitDown, agg.broken, agg.maxConsecutive,
                    round4(sealRate), agg.up, agg.down, round4(upRatio), 0.0,
                    round4(ma20Above), agg.totalAmount, agg.rows > 0
                            ? agg.totalAmount / agg.rows : 0.0,
                    round4(avgPct), round4(medianPct), round4(strongUpPct), round4(strongDownPct),
                    round4(strongUpPct - strongDownPct),
                    (int) Math.round(sub.profit()), (int) Math.round(sub.speculation()),
                    (int) Math.round(sub.resilience()), (int) Math.round(sub.trend()),
                    ladder.firstBoard(), ladder.ge2Count(), ladder.ge3Count(), ladder.ge5Count(),
                    ladder.ladderCompleteness(), ladder.promoPool(), ladder.promoRate(),
                    null));
        }
        return rows;
    }

    private static final class Agg {
        int rows;
        int up;
        int down;
        int strongUp;
        int strongDown;
        int limitUp;
        int limitDown;
        int broken;
        int maxConsecutive;
        double totalAmount;
        int ma20Valid;
        int ma20Above;
        int firstBoard;
        int ge2;
        int ge3;
        int ge5;
        int promoPool;
        int promoOk;
        final List<Double> pcts = new ArrayList<>();
        final Set<Integer> rungs = new HashSet<>();
    }

    // ── 内部：辅助 ──

    private List<Map<String, Object>> filterRange(List<Map<String, Object>> rows,
                                                  LocalDate start, LocalDate end) {
        if (start != null) {
            rows = rows.stream().filter(r -> !LocalDate.parse(String.valueOf(r.get("date")))
                    .isBefore(start)).toList();
        }
        if (end != null) {
            rows = rows.stream().filter(r -> !LocalDate.parse(String.valueOf(r.get("date")))
                    .isAfter(end)).toList();
        }
        return new ArrayList<>(rows);
    }

    private double num(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0.0;
    }

    private double median(List<Double> values) {
        if (values.isEmpty()) {
            return 0.0;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2)
                : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    /** 行 → 持久化/投影 map（snake 契约键，上游 regime_history 列名逐键对齐）。 */
    private static Map<String, Object> toMap(RegimeDayRow row, String phaseOverride) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", row.date().toString());
        m.put("state", row.state());
        m.put("score", row.score());
        m.put("limit_up", row.limitUp());
        m.put("limit_down", row.limitDown());
        m.put("broken_limit", row.brokenLimit());
        m.put("max_consecutive", row.maxConsecutive());
        m.put("seal_rate", row.sealRate());
        m.put("up_count", row.upCount());
        m.put("down_count", row.downCount());
        m.put("up_ratio", row.upRatio());
        m.put("index_pct", row.indexPct());
        m.put("above_ma20_pct", row.aboveMa20Pct());
        m.put("total_amount", row.totalAmount());
        m.put("avg_turnover", row.avgTurnover());
        m.put("avg_pct", row.avgPct());
        m.put("median_pct", row.medianPct());
        m.put("strong_up_pct", row.strongUpPct());
        m.put("strong_down_pct", row.strongDownPct());
        m.put("profit_score", row.profitScore());
        m.put("speculation_score", row.speculationScore());
        m.put("resilience_score", row.resilienceScore());
        m.put("trend_score", row.trendScore());
        m.put("first_board", row.firstBoard());
        m.put("ge2_count", row.ge2Count());
        m.put("ge3_count", row.ge3Count());
        m.put("ge5_count", row.ge5Count());
        m.put("ladder_completeness", row.ladderCompleteness());
        m.put("promo_pool", row.promoPool());
        m.put("promo_rate", row.promoRate());
        m.put("phase", phaseOverride != null ? phaseOverride : row.phase());
        return m;
    }

    /** 全序阶段重标（合并后的完整日序；写回每行 phase，返回标注天数）。 */
    private int relabelPhases(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return 0;
        }
        int n = rows.size();
        List<String> states = new ArrayList<>(n);
        double[] height = new double[n];
        double[] firstBoard = new double[n];
        double[] ge2 = new double[n];
        Double[] promo = new Double[n];
        double[] seal = new double[n];
        for (int i = 0; i < n; i++) {
            Map<String, Object> row = rows.get(i);
            states.add(row.get("state") == null ? null : String.valueOf(row.get("state")));
            height[i] = num(row.get("max_consecutive"));
            firstBoard[i] = num(row.get("first_board"));
            ge2[i] = num(row.get("ge2_count"));
            promo[i] = row.get("promo_rate") == null ? null : num(row.get("promo_rate"));
            seal[i] = num(row.get("seal_rate"));
        }
        String[] labels = MarketPhase.classifyPhaseSeries(states, height, firstBoard, ge2,
                promo, seal);
        for (int i = 0; i < n; i++) {
            rows.get(i).put("phase", labels[i]);
        }
        return n;
    }

    // ── 持久化 ──

    private Path historyPath() {
        return Path.of(dataProperties.getDir(), "regime_history", "history.json");
    }

    private List<Map<String, Object>> loadRows() {
        Path path = historyPath();
        if (!Files.isRegularFile(path)) {
            return new ArrayList<>();
        }
        try {
            JsonNode root = JSON.readTree(Files.readString(path, StandardCharsets.UTF_8));
            if (root.get("schema_version").asInt() != SCHEMA_VERSION || !root.has("rows")) {
                log.warn("regime history schema mismatch, treated as empty");
                return new ArrayList<>();
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (JsonNode node : root.get("rows")) {
                rows.add(JSON.convertValue(node, MAP_TYPE));
            }
            rows.sort(Comparator.comparing(m -> LocalDate.parse(String.valueOf(m.get("date")))));
            return rows;
        } catch (IOException | RuntimeException e) {
            log.warn("regime history unreadable, treated as empty: {}", e.toString());
            return new ArrayList<>();
        }
    }

    private void persist(List<Map<String, Object>> rows) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("schema_version", SCHEMA_VERSION);
        doc.put("generated_at", Instant.now().toString());
        doc.put("rows", rows);
        try {
            Path path = historyPath();
            Files.createDirectories(path.getParent());
            Path temp = Files.createTempFile(path.getParent(), ".history", ".tmp");
            Files.writeString(temp, JSON.writeValueAsString(doc), StandardCharsets.UTF_8);
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("regime history persist failed", e);
        }
    }
}
