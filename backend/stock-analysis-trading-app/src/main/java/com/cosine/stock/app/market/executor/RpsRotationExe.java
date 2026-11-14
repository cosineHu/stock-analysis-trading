package com.cosine.stock.app.market.executor;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.domain.indicator.EnrichedRow;
import com.cosine.stock.domain.rps.RpsSignals;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import com.cosine.stock.infrastructure.storage.market.ParquetEnrichedRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 维度涨幅轮动矩阵（撤 RPS-501；上游 services/rps_rotation.py
 * {@code build_rps_rotation} 直移）。每列（日期）各自把所有维度成员按当天
 * 平均涨幅从高到低排序，供「概念/行业分析 → 涨幅 RPS 轮动」渲染与 AI 轮动
 * 分析（{@code /api/rps/rotation-analyze}）。
 *
 * <p>数据来源全部复用现有资产（上游同思路，不引入新数据源）：
 * <ul>
 * <li>个股历史涨跌幅：enriched 面板逐分区 close 相邻相除（上游 enriched 存
 * change_pct 小数列；本仓面板无该列，按前复权 close 自算同口径），窗口起点
 * 再多读一个分区做前收盘种子（首日无前日行不产涨幅）；</li>
 * <li>维度成分映射：ext-data 配置行——{@code _dimension_field} 口径识别
 * （字段 name/label 含 概念/concept/theme = concept；行业/industry/sector =
 * industry），成员标签按分隔边界拆分（{@link DimensionIntradayExe} 同口径）。
 * 无任何维度配置 → <b>诚实空形</b>（dates/columns 空 + concept_count=0），
 * 不是 400——上游即如此（ext dimension not fetched yet 属正常态）。</li>
 * </ul>
 *
 * <p>行业层级：kind=industry 且 level 非空时按「一级-二级-三级」拆分取对应
 * 层级（段数不足取最后一段），同级下多个三级自然合并聚合。
 */
@Component
public class RpsRotationExe {

    public static final int DAYS_MIN = 7;
    public static final int DAYS_MAX = 30;
    /** 维度字段识别口径（上游 _dimension_field 候选词逐字）。 */
    static final Map<String, List<String>> DIM_NEEDLES = Map.of(
            "concept", List.of("概念", "concept", "theme"),
            "industry", List.of("行业", "industry", "sector"));
    /** 成员标签分隔符（上游 _DIMENSION_SEP 逐字：无连字符——行业路径靠 "-" 分层）。 */
    static final String DIM_SEPARATORS = "、,，;；|/\\s";

    private final ExtDataStore store;
    private final ParquetEnrichedRepository enriched;

    public RpsRotationExe(ExtDataStore store, ParquetEnrichedRepository enriched) {
        this.store = store;
        this.enriched = enriched;
    }

    /**
     * 构建维度涨幅轮动矩阵。
     *
     * @param days  最近 N 个交易日 [7,30]，默认 12
     * @param kind  concept 概念 / industry 行业
     * @param level 行业层级 1/2/3（仅 kind=industry 有效；null=原始全路径名）
     * @return {dates(最新最前), columns{日期:[[成员,涨幅],...]}, concept_count}
     */
    public Map<String, Object> rotation(Integer days, String kind, Integer level) {
        if (kind == null || !DIM_NEEDLES.containsKey(kind)) {
            throw new BizException("RPS-002", "kind 须为 concept 或 industry，收到: " + kind);
        }
        if (level != null && (level < 1 || level > 3)) {
            throw new BizException("RPS-002", "level 须为 1-3，收到: " + level);
        }
        int window = days == null ? 12 : Math.max(DAYS_MIN, Math.min(DAYS_MAX, days));

        LocalDate latest = enriched.latestPartitionDate();
        if (latest == null) {
            return empty();
        }

        // 1. 维度映射（symbol 大写 → 成员集合）
        Map<String, Set<String>> memberBySymbol = new LinkedHashMap<>();
        Set<String> members = new LinkedHashSet<>();
        loadDimensionMap(kind, memberBySymbol, members);
        if (memberBySymbol.isEmpty()) {
            return empty();
        }

        // 2. 窗口内个股涨跌幅（起点再往前一个分区做前收盘种子）
        LocalDate start = latest.minusDays((long) window * 2 + 10);
        List<EnrichedRow> rows = readWindowWithSeed(start, latest);
        if (rows.isEmpty()) {
            return empty();
        }
        Map<String, Map<LocalDate, Double>> pctBySymbol = computeChangePct(rows, start);

        // 3. symbol → 成员展开（一只股票拆多行；行业 level 在聚合前变换）
        Map<LocalDate, Map<String, List<Double>>> byDateMember = new TreeMap<>();
        for (Map.Entry<String, Map<LocalDate, Double>> e : pctBySymbol.entrySet()) {
            Set<String> own = memberBySymbol.get(e.getKey());
            if (own == null) {
                continue;
            }
            for (Map.Entry<LocalDate, Double> de : e.getValue().entrySet()) {
                for (String member : own) {
                    String label = transformMember(member, kind, level);
                    byDateMember.computeIfAbsent(de.getKey(), k -> new LinkedHashMap<>())
                            .computeIfAbsent(label, k -> new ArrayList<>()).add(de.getValue());
                }
            }
        }

        // 4. 聚合：每 (date, member) 等权平均（非有限值不入均值——停牌无行情日）
        List<String> datesDesc = new ArrayList<>();
        Map<String, List<RpsSignals.Cell>> columns = new LinkedHashMap<>();
        List<LocalDate> ascDays = new ArrayList<>(byDateMember.keySet());
        for (LocalDate day : ascDays) {
            Map<String, Double> avgByMember = new LinkedHashMap<>();
            for (Map.Entry<String, List<Double>> me
                    : byDateMember.get(day).entrySet()) {
                double sum = 0;
                int n = 0;
                for (double v : me.getValue()) {
                    if (Double.isFinite(v)) {
                        sum += v;
                        n++;
                    }
                }
                if (n > 0) {
                    avgByMember.put(me.getKey(), sum / n);
                }
            }
            if (avgByMember.isEmpty()) {
                continue;
            }
            List<Map.Entry<String, Double>> sorted = new ArrayList<>(avgByMember.entrySet());
            sorted.sort(Map.Entry.<String, Double>comparingByValue().reversed());
            List<RpsSignals.Cell> col = new ArrayList<>();
            for (Map.Entry<String, Double> me : sorted) {
                col.add(new RpsSignals.Cell(me.getKey(), round4(me.getValue())));
            }
            columns.put(day.toString(), col);
            datesDesc.add(day.toString());
        }
        // 最新在最前，截最近 window 天
        java.util.Collections.reverse(datesDesc);
        List<String> kept = datesDesc.size() > window
                ? datesDesc.subList(0, window) : datesDesc;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dates", kept);
        Map<String, List<RpsSignals.Cell>> keptColumns = new LinkedHashMap<>();
        for (String d : kept) {
            keptColumns.put(d, columns.get(d));
        }
        out.put("columns", keptColumns);
        out.put("concept_count", members.size());
        return out;
    }

    /** 维度映射装载（上游 _load_concept_map_df 简化对偶；无进程缓存）。 */
    private void loadDimensionMap(String kind, Map<String, Set<String>> memberBySymbol,
                                  Set<String> members) {
        List<String> needles = DIM_NEEDLES.get(kind);
        for (ExtDataStore.ExtConfigData config : store.list()) {
            String field = dimensionField(config, needles);
            if (field == null) {
                continue;
            }
            for (Map<String, Object> row : store.readRows(config.id(), config.mode(), null)) {
                Object dim = row.get(field);
                if (dim == null) {
                    continue;
                }
                Object symbol = row.get("symbol");
                if (symbol == null) {
                    continue;
                }
                for (String m : splitMembers(String.valueOf(dim))) {
                    memberBySymbol.computeIfAbsent(
                            String.valueOf(symbol).trim().toUpperCase(),
                            k -> new LinkedHashSet<>()).add(m);
                    members.add(m);
                }
            }
        }
    }

    /** 上游 _dimension_field 口径：fields[].name/label 含候选词（大小写不敏感）。 */
    private String dimensionField(ExtDataStore.ExtConfigData config, List<String> needles) {
        var fields = config.raw().path("fields");
        if (!fields.isArray()) {
            return null;
        }
        for (var field : fields) {
            String name = field.path("name").asText("");
            String label = field.path("label").asText("");
            String haystack = (name + " " + label).toLowerCase();
            for (String needle : needles) {
                if (haystack.contains(needle.toLowerCase())) {
                    return name;
                }
            }
        }
        return null;
    }

    /** 成员标签按分隔符边界拆分（去空去重，保序）。 */
    static List<String> splitMembers(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String part : raw.split("[" + DIM_SEPARATORS + "]+")) {
            String m = part.trim();
            if (!m.isEmpty()) {
                out.add(m);
            }
        }
        return new ArrayList<>(out);
    }

    /** 行业层级变换：按 "-" 拆分取第 level 段（段数不足取最后一段）。 */
    static String transformMember(String member, String kind, Integer level) {
        if (!"industry".equals(kind) || level == null) {
            return member;
        }
        String[] parts = member.split("-");
        int idx = Math.min(level - 1, parts.length - 1);
        return parts[idx].trim();
    }

    /** [start, latest] 全分区 + start 前最近一个分区（仅作前收盘种子）。 */
    private List<EnrichedRow> readWindowWithSeed(LocalDate start, LocalDate latest) {
        List<EnrichedRow> rows = new ArrayList<>();
        LocalDate seedPartition = null;
        for (LocalDate day : enriched.partitionDatesDesc()) {
            if (!day.isAfter(latest) && !day.isBefore(start)) {
                rows.addAll(enriched.readPartitionAll(day));
            } else if (day.isBefore(start) && seedPartition == null) {
                seedPartition = day;
                break;   // partitionDatesDesc 降序，首个早于 start 的即种子
            }
        }
        if (seedPartition != null) {
            rows.addAll(enriched.readPartitionAll(seedPartition));
        }
        rows.sort(Comparator.comparing(EnrichedRow::date));
        return rows;
    }

    /**
     * 逐标的按日期相邻 close 相除得 change_pct（前复权口径；close ≤0 或非有限
     * 行跳过且不携带前值——不造数）。仅保留 date ≥ start 的行。
     */
    static Map<String, Map<LocalDate, Double>> computeChangePct(List<EnrichedRow> rows,
                                                                LocalDate start) {
        Map<String, Map<LocalDate, Double>> out = new TreeMap<>();
        Map<String, Double> prevClose = new LinkedHashMap<>();
        for (EnrichedRow row : rows) {
            String symbol = row.symbol().trim().toUpperCase();
            double close = row.close();
            Double prev = prevClose.get(symbol);
            if (prev != null && prev > 0 && Double.isFinite(close) && close > 0
                    && !row.date().isBefore(start)) {
                out.computeIfAbsent(symbol, k -> new TreeMap<>())
                        .put(row.date(), close / prev - 1.0);
            }
            if (Double.isFinite(close) && close > 0) {
                prevClose.put(symbol, close);
            }
        }
        return out;
    }

    private static Map<String, Object> empty() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dates", List.of());
        out.put("columns", Map.of());
        out.put("concept_count", 0);
        return out;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
