package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.market.KlineRow;
import com.cosine.stock.domain.market.MinuteKlineRow;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetKlineRepository;
import com.cosine.stock.infrastructure.storage.market.ParquetMinuteKlineRepository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 盘中板块切换走势（撤 SECTOR-501；上游 services/sector_rotation.py
 * {@code build_sector_rotation} 直移）：全量分钟K按分钟桶聚合到板块，涨幅 +
 * 扩展资金流综合评分，领涨梯队换血（rotation）与 0 轴穿越（cross）统计。
 *
 * <p>口径逐条对齐上游：
 * <ul>
 * <li>分钟 pct = 分钟 close / ref − 1，ref 前一日K收盘优先 → 当日首根分钟
 * close 兜底（basis prev_close/first_close/mixed）；|pct| > 0.30（+1e-9 容差）
 * 视为脏点剔除不钳制（GH #473：钳制把假 -100% 写成真 -30%）；</li>
 * <li>桶化：每股桶内均值（成交额按桶合计）→ 板块等权均值（停牌缺分钟不放大
 * 权重）；市场对照线 = 全市场逐桶均值；</li>
 * <li>rotation：当前桶领涨前 10（top_set）与对照桶（距约 60 交易分钟，午休
 * 不计）的 top_set 交叠率互补；cross：板块涨幅符号翻转计数（≥0 计多方）；</li>
 * <li>综合分 = 涨幅 min-max 归一 ×0.5 + 资金流归一 ×0.5（资金流扩展列
 * "表id.列名" 用户选择，不可用退化纯涨幅；归一少于 2 有效值全给 50）；</li>
 * <li>自动榜排除名单（交易属性/指数成分/持仓/事件类标签桶）+ 成员数上限 300，
 * exclude_sectors 显式传参整体替换（空数组=关闭名称过滤）；momentum 排序
 * TopN 对半取样（前半走强组后半走弱组，否则热力图看不到强弱对比）。</li>
 * </ul>
 *
 * <p>无分钟分区 / 无维度映射 / 无成分行情 → 明确 no_data/empty 状态与原因，
 * 不静默、不造假点列。进程缓存 30s TTL（上游同；盘后数据稳定，防重复计算）。
 */
@Component
public class SectorRotationExe {

    /** 允许的分钟桶粒度（与 api/ext_data dimension-intraday 一致）。 */
    static final Set<Integer> ALLOWED_BUCKETS = Set.of(1, 5, 15);
    /** 切换走势对照窗口（分钟）。 */
    static final int RANK_WINDOW_MIN = 60;
    /** rotation 计算的领涨梯队宽度。 */
    static final int TOP_OVERLAP = 10;
    /** 活跃度窗口（分钟）。 */
    static final int ACTIVITY_WINDOW_MIN = 30;
    /** 自定义展示板块上限 / 活跃默认行数。 */
    static final int MAX_SERIES_ROWS = 20;
    static final int DEFAULT_SERIES_ROWS = 10;
    /** 自动榜成员数上限。 */
    static final int MAX_AUTO_MEMBERS = 300;
    /** exclude_sectors 参数条目上限。 */
    static final int MAX_EXCLUDE_PARAM = 100;
    /** 分钟 pct 物理边界（小数制）+ 容差（GH #473）。 */
    static final double PCT_PHYSICAL_BOUND = 0.30;
    static final double PCT_BOUND_EPS = 1e-9;
    static final List<String> SORT_MODES =
            List.of("activity", "score", "pct", "rank_change", "momentum", "flow");
    /** 自动活跃榜默认排除的属性类板块（名称子串匹配，上游名单逐字）。 */
    static final List<String> DEFAULT_EXCLUDE_SECTORS = List.of(
            "融资融券", "转融券", "转债标的", "含可转债", "沪股通", "深股通",
            "AH股", "B股", "GDR", "MSCI", "富时罗素", "标普道琼斯",
            "上证50", "上证180", "沪深300", "中证500", "中证800", "中证1000", "科创50",
            "重仓", "证金持股", "汇金概念",
            "预盈预增", "预亏预减", "昨日涨停", "昨日连板", "昨日触涨停", "昨日曾涨停",
            "次新", "ST板块", "ST股", "破净", "壳资源", "股权激励", "员工持股", "并购重组");

    private final ParquetMinuteKlineRepository minuteRepo;
    private final ParquetKlineRepository dailyRepo;
    private final DimensionMapExe dimensionMap;
    private final ExtDataStore store;

    private final Map<List<Object>, Map<String, Object>> cache = new ConcurrentHashMap<>();
    private final Map<List<Object>, Long> cacheTs = new ConcurrentHashMap<>();

    public SectorRotationExe(ParquetMinuteKlineRepository minuteRepo,
                             @Qualifier("parquetKlineRepository") ParquetKlineRepository dailyRepo,
                             DimensionMapExe dimensionMap, ExtDataStore store) {
        this.minuteRepo = minuteRepo;
        this.dailyRepo = dailyRepo;
        this.dimensionMap = dimensionMap;
        this.store = store;
    }

    /**
     * 构建盘中板块切换走势。
     *
     * @param flow           资金流扩展列 "表id.列名"，缺省纯涨幅
     * @param top            返回板块数上限 [5,100]
     * @param bucketMinutes  分钟桶 1/5/15
     * @param seriesNames    自定义展示板块（≤20）；null=自动榜
     * @param excludeSectors 自动榜排除板块；null=内置名单，空数组=关闭名称过滤
     * @param autoRows       自动模式展示行数 [1,20]，缺省 10
     * @param sortBy         activity/score/pct/rank_change/momentum/flow
     */
    public Map<String, Object> build(String kind, String flow, Integer top,
                                     Integer bucketMinutes, List<String> seriesNames,
                                     List<String> excludeSectors, Integer autoRows,
                                     String sortBy) {
        if (kind == null || RpsRotationExe.DIM_NEEDLES.keySet().stream()
                .noneMatch(k -> k.equals(kind))) {
            throw new BizException("SECTOR-002", "kind 须为 concept 或 industry，收到: " + kind);
        }
        if (sortBy == null || !SORT_MODES.contains(sortBy)) {
            throw new BizException("SECTOR-002",
                    "不支持的排序维度: " + sortBy + " (可选 " + SORT_MODES + ")");
        }
        int bucket = bucketMinutes == null ? 5 : bucketMinutes;
        if (!ALLOWED_BUCKETS.contains(bucket)) {
            throw new BizException("SECTOR-002",
                    "不支持的分钟桶: " + bucket + " (可选 " + ALLOWED_BUCKETS + ")");
        }
        int topN = Math.max(5, Math.min(100, top == null ? 30 : top));
        String flowField = flow == null || flow.isBlank() ? null : flow.strip();
        List<String> series = seriesNames == null ? null
                : seriesNames.stream().filter(n -> n != null && !n.strip().isEmpty())
                .map(String::strip).distinct().limit(MAX_SERIES_ROWS).toList();
        List<String> exclude = excludeSectors == null ? DEFAULT_EXCLUDE_SECTORS
                : excludeSectors.stream().filter(n -> n != null && !n.strip().isEmpty())
                .map(String::strip).distinct().limit(MAX_EXCLUDE_PARAM).toList();
        int rowsLimit = autoRows == null ? DEFAULT_SERIES_ROWS
                : Math.max(1, Math.min(MAX_SERIES_ROWS, autoRows));

        List<Object> cacheKey = List.of(kind, flowField == null ? "" : flowField, topN,
                bucket, series == null ? List.of() : series, exclude, rowsLimit, sortBy);
        long now = System.currentTimeMillis();
        Map<String, Object> hit = cache.get(cacheKey);
        Long ts = cacheTs.get(cacheKey);
        if (hit != null && ts != null && now - ts < 30_000L) {
            return hit;
        }
        Map<String, Object> result = compute(kind, flowField, topN, bucket, series,
                exclude, rowsLimit, sortBy);
        if (cache.size() >= 32 && !cache.containsKey(cacheKey)) {
            cache.clear();   // 有界淘汰（上游 LRU 简化为整体清空：参数组合有限）
        }
        cache.put(cacheKey, result);
        cacheTs.put(cacheKey, now);
        return result;
    }

    private Map<String, Object> compute(String kind, String flowField, int topN,
                                        int bucketMinutes, List<String> seriesNames,
                                        List<String> excludeSectors, int autoRows,
                                        String sortBy) {
        List<LocalDate> partitions = minuteRepo.partitionDatesDesc().stream()
                .sorted().toList();
        if (partitions.isEmpty()) {
            return noData("minute_missing", kind);
        }
        LocalDate target = partitions.get(partitions.size() - 1);

        Map<String, Set<String>> memberBySymbol = dimensionMap.load(kind);
        int memberCount = dimensionMap.memberCount(kind);
        if (memberBySymbol == null || memberBySymbol.isEmpty()) {
            Map<String, Object> out = noData("members_missing", kind);
            out.put("date", target.toString());
            return out;
        }

        // 当日全市场分钟 → 逐标的桶均值 + amount 合计；pct = close/ref − 1
        List<MinuteKlineRow> bars = minuteRepo.readPartitionAll(target).stream()
                .filter(r -> r.close() > 0 && Double.isFinite(r.close()))
                .toList();
        if (bars.isEmpty()) {
            Map<String, Object> out = noData("minute_empty", kind);
            out.put("date", target.toString());
            return out;
        }
        boolean hasAmount = bars.stream().anyMatch(r -> r.amount() != null);
        Map<String, Double> prevClose = prevDailyClose(target);
        Map<String, Double> ref = new LinkedHashMap<>();
        Map<String, Double> firstClose = new LinkedHashMap<>();
        for (MinuteKlineRow bar : bars.stream()
                .sorted(Comparator.comparing(MinuteKlineRow::datetime)).toList()) {
            String b = bare(bar.symbol());
            firstClose.putIfAbsent(b, bar.close());
            Double prev = prevClose.get(b);
            if (prev != null && prev > 0) {
                ref.putIfAbsent(b, prev);
            }
        }
        for (String b : firstClose.keySet()) {
            ref.putIfAbsent(b, firstClose.get(b));
        }
        int nPrev = (int) ref.entrySet().stream().filter(e ->
                prevClose.containsKey(e.getKey())
                        && prevClose.get(e.getKey()).equals(e.getValue())).count();
        String basis = nPrev == ref.size() ? "prev_close"
                : nPrev == 0 ? "first_close" : "mixed";

        // 桶内聚合：每股 (桶均值 pct, amount 合计) → 板块等权均值 + 成员数
        Map<String, Map<LocalDateTime, List<Double>>> pctBySymbolBucket = new LinkedHashMap<>();
        Map<String, Map<LocalDateTime, Double>> amtBySymbolBucket = new LinkedHashMap<>();
        for (MinuteKlineRow bar : bars) {
            String b = bare(bar.symbol());
            Double base = ref.get(b);
            if (base == null || base <= 0) {
                continue;
            }
            double pct = bar.close() / base - 1.0;
            if (Math.abs(pct) > PCT_PHYSICAL_BOUND + PCT_BOUND_EPS) {
                continue;   // 脏点剔除不钳制（GH #473）
            }
            LocalDateTime bucketTime = truncate(bar.datetime(), bucketMinutes);
            pctBySymbolBucket.computeIfAbsent(b, k -> new LinkedHashMap<>())
                    .computeIfAbsent(bucketTime, k -> new ArrayList<>()).add(pct);
            if (bar.amount() != null && Double.isFinite(bar.amount())) {
                amtBySymbolBucket.computeIfAbsent(b, k -> new LinkedHashMap<>())
                        .merge(bucketTime, bar.amount(), Double::sum);
            }
        }
        // (桶, 成员) → 等权均值 + n + amount 合计
        Map<LocalDateTime, Map<String, Double>> sectorPct = new TreeMap<>();
        Map<LocalDateTime, Map<String, Integer>> sectorN = new TreeMap<>();
        Map<LocalDateTime, Map<String, Double>> sectorAmt = new TreeMap<>();
        for (Map.Entry<String, Map<LocalDateTime, List<Double>>> e
                : pctBySymbolBucket.entrySet()) {
            Set<String> own = memberBySymbol.get(e.getKey());
            if (own == null) {
                continue;
            }
            for (Map.Entry<LocalDateTime, List<Double>> be : e.getValue().entrySet()) {
                double avg = be.getValue().stream().mapToDouble(Double::doubleValue).average()
                        .orElse(Double.NaN);
                if (!Double.isFinite(avg)) {
                    continue;
                }
                Double amt = amtBySymbolBucket
                        .getOrDefault(e.getKey(), Map.of()).get(be.getKey());
                for (String member : own) {
                    sectorPct.computeIfAbsent(be.getKey(), k -> new TreeMap<>())
                            .merge(member, avg, Double::sum);
                    sectorN.computeIfAbsent(be.getKey(), k -> new TreeMap<>())
                            .merge(member, 1, Integer::sum);
                }
                // amount 合计按 (桶, 成员) 累加（每股 amount 全额计入其所属每个成员——
                // 上游 join 后 group sum 同口径，多成员股票重复计入）
                if (amt != null) {
                    for (String member : own) {
                        sectorAmt.computeIfAbsent(be.getKey(), k -> new TreeMap<>())
                                .merge(member, amt, Double::sum);
                    }
                }
            }
        }
        // 板块等权均值 = sum(每股桶均值) / n
        for (Map.Entry<LocalDateTime, Map<String, Double>> e : sectorPct.entrySet()) {
            Map<String, Integer> n = sectorN.get(e.getKey());
            e.getValue().replaceAll((k, v) -> v / n.get(k));
        }
        if (sectorPct.isEmpty()) {
            Map<String, Object> out = emptyShape("no_member_bars", target, kind);
            return out;
        }

        // 市场对照线 + 逐桶领涨 + 0 轴穿越
        // 市场对照线：全市场口径（上游 buckets.group_by(_bucket).mean(_pct)——
        // 池化所有标的逐分钟 pct 求均值，非板块均值再平均）
        List<LocalDateTime> bucketAxis = new ArrayList<>(sectorPct.keySet());
        Map<LocalDateTime, Double> marketPct = new LinkedHashMap<>();
        for (LocalDateTime t : bucketAxis) {
            List<Double> pooled = new ArrayList<>();
            for (Map<LocalDateTime, List<Double>> series : pctBySymbolBucket.values()) {
                List<Double> at = series.get(t);
                if (at != null) {
                    pooled.addAll(at);
                }
            }
            double avg = pooled.stream().mapToDouble(Double::doubleValue).average().orElse(Double.NaN);
            marketPct.put(t, Double.isFinite(avg) ? r4(avg) : null);
        }
        List<Map<String, Object>> perBucket = new ArrayList<>();
        Map<String, Integer> prevSign = new LinkedHashMap<>();
        List<Map<String, Object>> crossEvents = new ArrayList<>();
        for (LocalDateTime t : bucketAxis) {
            Map<String, Double> m = sectorPct.get(t);
            List<Map.Entry<String, Double>> sorted = new ArrayList<>(m.entrySet());
            sorted.sort(Map.Entry.<String, Double>comparingByValue().reversed());
            List<String> names = new ArrayList<>();
            List<Double> pcts = new ArrayList<>();
            for (Map.Entry<String, Double> e : sorted) {
                names.add(e.getKey());
                pcts.add(r4(e.getValue()));
            }
            int crossUp = 0;
            int crossDown = 0;
            for (int i = 0; i < names.size(); i++) {
                int sign = pcts.get(i) >= 0 ? 1 : -1;
                Integer prev = prevSign.get(names.get(i));
                if (prev != null && prev != sign) {
                    Map<String, Object> event = new LinkedHashMap<>();
                    event.put("time", hhmm(t));
                    event.put("name", names.get(i));
                    event.put("dir", sign > 0 ? "up" : "down");
                    event.put("pct", pcts.get(i));
                    if (sign > 0) {
                        crossUp++;
                    } else {
                        crossDown++;
                    }
                    crossEvents.add(event);
                }
                prevSign.put(names.get(i), sign);
            }
            Set<String> topSet = new LinkedHashSet<>(names.subList(0,
                    Math.min(TOP_OVERLAP, names.size())));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("bucketTime", t);
            item.put("names", names);
            item.put("pct", pcts);
            item.put("topSet", topSet);
            item.put("leader", names.get(0));
            item.put("leaderPct", sorted.get(0).getValue());
            item.put("crossUp", crossUp);
            item.put("crossDown", crossDown);
            perBucket.add(item);
        }

        // 对照窗口：距当前桶约 60 交易分钟（午休不计）的最近历史桶
        Map<String, Integer> rankNow = new LinkedHashMap<>();
        List<String> lastNames = (List<String>) perBucket.get(perBucket.size() - 1).get("names");
        for (int i = 0; i < lastNames.size(); i++) {
            rankNow.put(lastNames.get(i), i + 1);
        }
        int lastIndex = perBucket.size() - 1;
        Integer refIndex = referenceIndex(perBucket, lastIndex);
        Map<String, Integer> rankPrev = new LinkedHashMap<>();
        Map<String, Double> pctPrevMap = new LinkedHashMap<>();
        if (refIndex != null) {
            List<String> prevNames = (List<String>) perBucket.get(refIndex).get("names");
            for (int i = 0; i < prevNames.size(); i++) {
                rankPrev.put(prevNames.get(i), i + 1);
            }
            List<Double> prevPcts = (List<Double>) perBucket.get(refIndex).get("pct");
            for (int i = 0; i < prevNames.size(); i++) {
                pctPrevMap.put(prevNames.get(i), prevPcts.get(i));
            }
        }

        List<Map<String, Object>> timeline = new ArrayList<>();
        for (int index = 0; index < perBucket.size(); index++) {
            Map<String, Object> item = perBucket.get(index);
            double overlap = 1.0;
            Integer back = referenceIndex(perBucket, index);
            if (back != null) {
                Set<String> topSet = (Set<String>) item.get("topSet");
                Set<String> backSet = (Set<String>) perBucket.get(back).get("topSet");
                Set<String> union = new HashSet<>(topSet);
                union.retainAll(backSet);
                int width = Math.min(TOP_OVERLAP, Math.min(topSet.size(), backSet.size()));
                overlap = width == 0 ? 1.0 : (double) union.size() / width;
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("time", hhmm((LocalDateTime) item.get("bucketTime")));
            t.put("rotation", Math.round((1.0 - Math.min(1.0, Math.max(0.0, overlap))) * 10000.0)
                    / 10000.0);
            t.put("leader", item.get("leader"));
            t.put("leader_pct", r4((Double) item.get("leaderPct")));
            t.put("market_pct", marketPct.get(item.get("bucketTime")));
            t.put("cross_up", item.get("crossUp"));
            t.put("cross_down", item.get("crossDown"));
            timeline.add(t);
        }

        // 资金流（扩展列；板块 = 成分股数值合计）
        Map<String, Double> flowByMember = new LinkedHashMap<>();
        boolean flowAvailable = false;
        if (flowField != null) {
            Map<String, Double> flowBySymbol = loadFlow(flowField);
            if (flowBySymbol != null) {
                for (Map.Entry<String, Set<String>> e : memberBySymbol.entrySet()) {
                    Double f = flowBySymbol.get(e.getKey());
                    if (f == null) {
                        continue;
                    }
                    for (String member : e.getValue()) {
                        flowByMember.merge(member, f, Double::sum);
                    }
                }
                flowAvailable = !flowByMember.isEmpty();
            }
        }

        // 成分总数（裸代码口径——上游 member_df 同时含全代码与裸代码两行，
        // 去掉带点全代码防双计；本仓映射 symbol 已裸大写，直接计数）
        Map<String, Integer> membersCountBySector = new LinkedHashMap<>();
        for (Set<String> members : memberBySymbol.values()) {
            for (String member : members) {
                membersCountBySector.merge(member, 1, Integer::sum);
            }
        }
        Map<String, Integer> nWithBars = new LinkedHashMap<>();
        Map<String, Double> lastPctMap = sectorPct.get(bucketAxis.get(lastIndex));
        Map<String, Integer> lastNMap = sectorN.get(bucketAxis.get(lastIndex));
        for (Map.Entry<String, Double> e : lastPctMap.entrySet()) {
            nWithBars.put(e.getKey(),
                    lastNMap.getOrDefault(e.getKey(), 0));
        }

        // 活跃度：最近 30 分钟成分股成交额合计（量额缺失不可用）
        Map<String, Double> activityMap = new LinkedHashMap<>();
        if (hasAmount && !sectorAmt.isEmpty()) {
            int k = Math.max(1, Math.round((float) ACTIVITY_WINDOW_MIN / bucketMinutes));
            List<LocalDateTime> recent = bucketAxis.subList(
                    Math.max(0, bucketAxis.size() - k), bucketAxis.size());
            for (LocalDateTime t : recent) {
                for (Map.Entry<String, Double> e
                        : sectorAmt.getOrDefault(t, Map.of()).entrySet()) {
                    activityMap.merge(e.getKey(), e.getValue(), Double::sum);
                }
            }
        }

        Set<String> allNames = new TreeSet<>();
        for (Map<String, Object> item : perBucket) {
            allNames.addAll((List<String>) item.get("names"));
        }
        Map<String, Double> pctNow = new LinkedHashMap<>();
        for (int i = 0; i < lastNames.size(); i++) {
            pctNow.put(lastNames.get(i), ((List<Double>) perBucket.get(lastIndex).get("pct")).get(i));
        }
        List<Double> pctValues = new ArrayList<>();
        for (String name : lastNames) {
            pctValues.add(pctNow.get(name));
        }
        List<Double> pctNorm = normalize0To100(pctValues);
        List<Double> flowValues = new ArrayList<>();
        for (String name : lastNames) {
            flowValues.add(flowAvailable ? flowByMember.get(name) : null);
        }
        List<Double> flowNorm = flowAvailable ? normalize0To100(flowValues) : null;

        List<Map<String, Object>> sectors = new ArrayList<>();
        for (int i = 0; i < lastNames.size(); i++) {
            String name = lastNames.get(i);
            Double score;
            if (flowAvailable && flowNorm.get(i) != null) {
                score = 0.5 * pctNorm.get(i) + 0.5 * flowNorm.get(i);
            } else {
                score = pctNorm.get(i);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("pct_now", pctNow.get(name));
            row.put("pct_prev", pctPrevMap.get(name));
            row.put("rank_now", rankNow.get(name));
            row.put("rank_prev", rankPrev.get(name));
            Integer rankChange = rankPrev.containsKey(name) && rankNow.containsKey(name)
                    ? rankPrev.get(name) - rankNow.get(name) : null;
            row.put("rank_change", rankChange);
            row.put("flow", flowAvailable ? r4(flowByMember.get(name)) : null);
            row.put("score", score == null ? null : Math.round(score * 100.0) / 100.0);
            row.put("n_members", membersCountBySector.getOrDefault(name, 0));
            row.put("n_members_with_bars", nWithBars.getOrDefault(name, 0));
            sectors.add(row);
        }
        sectors.sort((a, b) -> {
            Double sa = (Double) a.get("score");
            Double sb = (Double) b.get("score");
            boolean ha = sa != null;
            boolean hb = sb != null;
            if (ha != hb) {
                return ha ? -1 : 1;
            }
            if (ha) {
                return Double.compare(sb, sa);
            }
            return 0;
        });

        List<Map<String, Object>> universe = new ArrayList<>();
        for (String name : allNames) {
            Double activity = hasAmount ? activityMap.get(name) : null;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("pct_now", pctNow.get(name));
            row.put("activity", r4(activity));
            row.put("n_members", membersCountBySector.getOrDefault(name, 0));
            row.put("n_members_with_bars", nWithBars.getOrDefault(name, 0));
            row.put("excluded", !autoEligible(name,
                    membersCountBySector.getOrDefault(name, 0), excludeSectors));
            universe.add(row);
        }
        universe.sort((a, b) -> {
            Double aa = (Double) a.get("activity");
            Double ab = (Double) b.get("activity");
            boolean ha = aa != null;
            boolean hb = ab != null;
            if (ha != hb) {
                return ha ? -1 : 1;
            }
            if (ha) {
                return Double.compare(ab, aa);
            }
            return 0;
        });

        // 展示板块与分钟桶涨幅矩阵
        List<String> displayNames;
        if (seriesNames != null && !seriesNames.isEmpty()) {
            displayNames = seriesNames.stream().filter(allNames::contains).toList();
        } else {
            List<String> ranked = rankForMode(sortBy, sectors, activityMap, hasAmount,
                    flowByMember, flowAvailable);
            List<String> eligible = ranked.stream()
                    .filter(n -> autoEligible(n,
                            membersCountBySector.getOrDefault(n, 0), excludeSectors))
                    .toList();
            if ("momentum".equals(sortBy) && eligible.size() > autoRows) {
                int half = (autoRows + 1) / 2;
                int rest = autoRows - half;
                displayNames = new ArrayList<>(eligible.subList(0, half));
                if (rest > 0) {
                    displayNames.addAll(eligible.subList(eligible.size() - rest, eligible.size()));
                }
            } else {
                displayNames = eligible.subList(0, Math.min(autoRows, eligible.size()));
            }
            if (displayNames.size() < autoRows) {
                displayNames = ranked.subList(0, Math.min(autoRows, ranked.size()));
            }
        }
        List<String> bucketsHhmm = new ArrayList<>();
        List<Map<String, Double>> pctMaps = new ArrayList<>();
        for (Map<String, Object> item : perBucket) {
            bucketsHhmm.add(hhmm((LocalDateTime) item.get("bucketTime")));
            Map<String, Double> m = new LinkedHashMap<>();
            List<String> ns = (List<String>) item.get("names");
            List<Double> ps = (List<Double>) item.get("pct");
            for (int i = 0; i < ns.size(); i++) {
                m.put(ns.get(i), ps.get(i));
            }
            pctMaps.add(m);
        }
        List<List<Double>> matrix = new ArrayList<>();
        for (String name : displayNames) {
            List<Double> seriesRow = new ArrayList<>();
            for (Map<String, Double> m : pctMaps) {
                seriesRow.add(m.get(name));
            }
            matrix.add(seriesRow);
        }
        Map<String, Object> seriesOut = new LinkedHashMap<>();
        seriesOut.put("buckets", bucketsHhmm);
        seriesOut.put("sectors", displayNames);
        seriesOut.put("matrix", matrix);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("date", target.toString());
        out.put("kind", kind);
        out.put("basis", basis);
        out.put("flow_field", flowField);
        out.put("flow_available", flowAvailable);
        out.put("bucket_minutes", bucketMinutes);
        out.put("member_count", memberCount);
        out.put("default_exclude_sectors", DEFAULT_EXCLUDE_SECTORS);
        out.put("max_auto_members", MAX_AUTO_MEMBERS);
        out.put("as_of", hhmm(bucketAxis.get(lastIndex)));
        out.put("timeline", timeline);
        // 末 120 条倒序（最新在前，上游 list(reversed(cross_events[-120:]))）
        List<Map<String, Object>> lastEvents = new ArrayList<>(crossEvents.subList(
                Math.max(0, crossEvents.size() - 120), crossEvents.size()));
        Collections.reverse(lastEvents);
        out.put("cross_events", lastEvents);
        out.put("sectors", sectors.subList(0, Math.min(topN, sectors.size())));
        out.put("series", seriesOut);
        out.put("universe", universe);
        return out;
    }

    /** 上游 _reference_index：距 index 桶约 60 交易分钟的最近历史桶。 */
    private Integer referenceIndex(List<Map<String, Object>> perBucket, int index) {
        LocalDateTime current = (LocalDateTime) perBucket.get(index).get("bucketTime");
        double currentMinutes = tradingMinutesElapsed(current);
        for (int back = index - 1; back >= 0; back--) {
            double delta = currentMinutes - tradingMinutesElapsed(
                    (LocalDateTime) perBucket.get(back).get("bucketTime"));
            if (delta >= RANK_WINDOW_MIN) {
                return back;
            }
        }
        return index > 0 ? 0 : null;
    }

    /** 上游 market_time.trading_minutes_elapsed_from_dt 直移（北京时间口径）。 */
    static double tradingMinutesElapsed(LocalDateTime dt) {
        LocalTime t = dt.toLocalTime();
        if (dt.getDayOfWeek().getValue() >= 6) {
            return 240.0;
        }
        LocalTime morningStart = LocalTime.of(9, 30);
        LocalTime morningEnd = LocalTime.of(11, 30);
        LocalTime afternoonStart = LocalTime.of(13, 0);
        LocalTime afternoonEnd = LocalTime.of(15, 0);
        if (t.isBefore(morningStart)) {
            return 0.0;
        }
        if (t.isBefore(morningEnd)) {
            return (dt.getHour() * 60 + dt.getMinute() - 9 * 60 - 30) + dt.getSecond() / 60.0;
        }
        if (t.isBefore(afternoonStart)) {
            return 120.0;
        }
        if (t.isBefore(afternoonEnd)) {
            return 120.0 + (dt.getHour() * 60 + dt.getMinute() - 13 * 60) + dt.getSecond() / 60.0;
        }
        return 240.0;
    }

    /** 资金流扩展列（上游 _load_sector_flow 对偶）：最新分区行 → (裸代码 → 数值)。 */
    private Map<String, Double> loadFlow(String flowField) {
        String configId = flowField.substring(0, flowField.indexOf('.'));
        String column = flowField.substring(flowField.indexOf('.') + 1);
        if (configId.isBlank() || column.isBlank()) {
            return null;
        }
        ExtDataStore.ExtConfigData config = store.get(configId).orElse(null);
        if (config == null) {
            return null;
        }
        List<Map<String, Object>> rows = store.readRows(configId, config.mode(), null);
        if (rows.isEmpty()) {
            return null;
        }
        String symbolCol = null;
        for (String candidate : List.of("symbol", "code", "股票代码", "代码")) {
            if (rows.get(0).containsKey(candidate)) {
                symbolCol = candidate;
                break;
            }
        }
        if (symbolCol == null) {
            return null;
        }
        Map<String, Double> out = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {   // 逐行顺序覆盖 = 每标的最后一行胜
            Object sym = row.get(symbolCol);
            Object val = row.get(column);
            if (sym == null || val == null) {
                continue;
            }
            try {
                double f = Double.parseDouble(String.valueOf(val).trim());
                if (Double.isFinite(f) && f != 0.0) {
                    out.put(bare(String.valueOf(sym)), f);
                }
            } catch (NumberFormatException ignored) {
                // 非数值剔除（资金流是增强维度，不阻断）
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** 上游 _rank_for_mode 直移：自动榜按所选维度返回板块名降序（未过滤）。 */
    private List<String> rankForMode(String sortBy, List<Map<String, Object>> sectors,
                                     Map<String, Double> activityMap, boolean hasAmount,
                                     Map<String, Double> flowByMember, boolean flowAvailable) {
        if ("activity".equals(sortBy)) {
            if (hasAmount && !activityMap.isEmpty()) {
                List<String> out = new ArrayList<>(activityMap.keySet());
                out.sort((a, b) -> Double.compare(activityMap.get(b), activityMap.get(a)));
                return out;
            }
            return names(sectors);
        }
        if ("flow".equals(sortBy) && flowAvailable) {
            List<String> out = new ArrayList<>(sectors.stream().map(s -> (String) s.get("name")).toList());
            out.sort((a, b) -> {
                Double va = flowByMember.get(a);
                Double vb = flowByMember.get(b);
                boolean ha = va != null;
                boolean hb = vb != null;
                if (ha != hb) {
                    return ha ? -1 : 1;
                }
                return Double.compare(vb == null ? 0.0 : vb, va == null ? 0.0 : va);
            });
            return out;
        }
        if ("pct".equals(sortBy)) {
            return sortedNames(sectors, "pct_now");
        }
        if ("rank_change".equals(sortBy)) {
            return sortedNames(sectors, "rank_change");
        }
        if ("momentum".equals(sortBy)) {
            List<Map<String, Object>> sorted = new ArrayList<>(sectors);
            sorted.sort((a, b) -> {
                Double pa = (Double) a.get("pct_now");
                Double pb = (Double) b.get("pct_now");
                Double qa = (Double) a.get("pct_prev");
                Double qb = (Double) b.get("pct_prev");
                boolean ha = pa != null && qa != null;
                boolean hb = pb != null && qb != null;
                if (ha != hb) {
                    return ha ? -1 : 1;
                }
                double da = (pa == null ? 0.0 : pa) - (qa == null ? 0.0 : qa);
                double db = (pb == null ? 0.0 : pb) - (qb == null ? 0.0 : qb);
                return Double.compare(db, da);
            });
            return names(sorted);
        }
        return names(sectors);
    }

    private static List<String> names(List<Map<String, Object>> rows) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            out.add((String) row.get("name"));
        }
        return out;
    }

    private static List<String> sortedNames(List<Map<String, Object>> rows, String key) {
        List<Map<String, Object>> sorted = new ArrayList<>(rows);
        sorted.sort((a, b) -> {
            Object va = a.get(key);
            Object vb = b.get(key);
            boolean ha = va instanceof Number;
            boolean hb = vb instanceof Number;
            if (ha != hb) {
                return ha ? -1 : 1;
            }
            if (ha) {
                return Double.compare(((Number) vb).doubleValue(), ((Number) va).doubleValue());
            }
            return 0;
        });
        return names(sorted);
    }

    static boolean autoEligible(String name, int nMembers, List<String> excludeSectors) {
        if (nMembers > MAX_AUTO_MEMBERS) {
            return false;
        }
        return excludeSectors.stream().noneMatch(name::contains);
    }

    /** 上游 _normalize_0_100 直移：min-max 归一；少于 2 有效值或全等时全给 50。 */
    static List<Double> normalize0To100(List<Double> values) {
        List<Double> valid = values.stream().filter(v -> v != null && Double.isFinite(v)).toList();
        List<Double> out = new ArrayList<>();
        if (valid.isEmpty()) {
            for (int i = 0; i < values.size(); i++) {
                out.add(null);
            }
            return out;
        }
        double min = valid.stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double max = valid.stream().mapToDouble(Double::doubleValue).max().orElse(0);
        if (valid.size() == 1 || Double.compare(max, min) == 0) {
            for (Double v : values) {
                out.add(v == null ? null : 50.0);
            }
            return out;
        }
        double span = max - min;
        for (Double v : values) {
            out.add(v == null ? null : (v - min) / span * 100.0);
        }
        return out;
    }

    /** 前一交易日收盘（DimensionIntradayExe.prevDailyClose 同口径，就地实现）。 */
    private Map<String, Double> prevDailyClose(LocalDate day) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (LocalDate candidate : dailyRepo.partitionDatesDesc()) {
            if (!candidate.isBefore(day)) {
                continue;
            }
            for (KlineRow row : dailyRepo.readPartitionAll(candidate)) {
                if (Double.isFinite(row.close()) && row.close() > 0) {
                    out.putIfAbsent(bare(row.symbol()), row.close());
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        return out;
    }

    private static LocalDateTime truncate(LocalDateTime dt, int minutes) {
        int total = dt.getHour() * 60 + dt.getMinute();
        int truncated = (total / minutes) * minutes;
        return dt.toLocalDate().atTime(truncated / 60, truncated % 60);
    }

    private static String bare(String symbol) {
        String s = symbol == null ? "" : symbol.trim();
        int dot = s.indexOf('.');
        return dot > 0 ? s.substring(0, dot) : s;
    }

    private static String hhmm(LocalDateTime t) {
        return "%02d:%02d".formatted(t.getHour(), t.getMinute());
    }

    private static Double r4(Double v) {
        return v == null || !Double.isFinite(v) ? null : Math.round(v * 10000.0) / 10000.0;
    }

    private static Map<String, Object> noData(String reason, String kind) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "no_data");
        out.put("reason", reason);
        out.put("kind", kind);
        return out;
    }

    private static Map<String, Object> emptyShape(String reason, LocalDate target, String kind) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "empty");
        out.put("reason", reason);
        out.put("date", target.toString());
        out.put("kind", kind);
        return out;
    }
}
