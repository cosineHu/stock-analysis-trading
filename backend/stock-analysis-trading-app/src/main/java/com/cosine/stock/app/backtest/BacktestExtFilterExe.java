package com.cosine.stock.app.backtest;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.BacktestErrors;
import com.cosine.stock.app.market.executor.ExtColumns;
import com.cosine.stock.domain.backtest.StrategyBacktestService;
import com.cosine.stock.infrastructure.storage.market.ExtDataStore;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;

/**
 * 回测扩展数据执行面（M142，上游 {@code entry_filtering.py} + ext_factors 帧注入
 * 的 Java 对偶）：每次回测运行一个 {@link ExtRunIndex} 值源——引用 (表, 日分区)
 * 首次触达时<b>惰性装载</b>（小 LRU 窗口：日循环访问模式下单分区滑过即弃，
 * 全市场时序表不再吃整段历史内存），overlay / csg_ 条件取值与 entry_filters 门
 * 共用同一实例（同一运行同一份数据视图）。
 *
 * <p>上游语义对齐（评估轨严格 PIT，M140 双轨纪律的回测延伸）：
 * <ul>
 *   <li><b>个股级</b>：分区<b>恰为</b>决策日（entry 日）——缺席/缺格 →
 *       fail-closed false（上游 stock 路径 {@code fill_null(False)} 同口径）；</li>
 *   <li><b>市场级</b>：取入场日的<b>上一交易日</b>分区（入场决策时唯一确定可得，
 *       上游 {@code market_pass} 的 previous_date join 同口径）——分区缺席/值缺失
 *       <b>loud</b> 抛（上游 covered 判定同语义：市场级静默 false = 悄悄整段清零
 *       入场，比报错更危险）；</li>
 *   <li>未知扩展列 loud（静默 NaN = 悄悄放宽条件，M140 SCREENER-008 同纪律）；
 *       snapshot 表不进回测（回看即未来函数，{@link ExtColumns#resolve} 时序限定
 *       同口径）。</li>
 * </ul>
 *
 * <p>dtype 通道（上游 entry_filtering._conditions 同表）：数值字段（float/int）
 * 走 {@code > >= < <= == !=} + 有限数值阈值；字符串字段走 {@code == != contains}
 * （概念/行业归属筛选——csg_/overlay 条件仍数值-only，与 M140 评估面同界）。
 */
@Component
public class BacktestExtFilterExe {

    private static final int SLICE_CACHE_MAX = 8;

    private final ExtDataStore store;

    public BacktestExtFilterExe(ExtDataStore store) {
        this.store = store;
    }

    // ── 运行级值源 ────────────────────────────────────────────────────

    /**
     * 一次回测运行的扩展值源：非线程安全（回测任务单虚拟线程串行求值）。
     * 分区按求值日逐日惰性装载（日循环访问模式下 LRU 窗口即整份工作集），
     * 无需预扫整段模拟域。
     */
    public ExtRunIndex index() {
        return new ExtRunIndex();
    }

    public final class ExtRunIndex {

        /** ext_ 合成列 → 反查目标（{@link #value} 首次触达时装载）。 */
        private final Map<String, ExtColumns.Target> resolved = new HashMap<>();
        /** configId → 分区日期集（升序，运行内 memo）。 */
        private final Map<String, List<String>> partitionsByConfig = new HashMap<>();
        /** configId|date → 分区切片（symbol 索引 / 市场级末行；小 LRU）。 */
        private final Map<String, Slice> slices =
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Slice> eldest) {
                        return size() > SLICE_CACHE_MAX;
                    }
                };

        /**
         * overlay / csg_ 条件取值（{@code StrategyBacktestRequest.ExtLookup} 缝实现）：
         * 数值口径——缺格/非数值/市场级表（无 symbol 列）→ NaN（条件 fail-closed
         * 不命中，上游矩阵路径「缺失 (标的,日期) 为 NaN」同语义）。
         */
        public double value(String column, String symbol, LocalDate asOf) {
            ExtColumns.Target target = ensure(column);
            Map<String, Map<String, Object>> bySymbol = symbolSlice(target.configId(), asOf);
            if (bySymbol == null) {
                return Double.NaN;
            }
            Map<String, Object> row = bySymbol.get(symbol);
            Double v = row == null ? null : toDouble(row.get(target.field()));
            return v == null ? Double.NaN : v;
        }

        /** 未知列 loud（静默 NaN = 悄悄放宽条件——M140 SCREENER-008 同纪律）。 */
        private ExtColumns.Target ensure(String column) {
            ExtColumns.Target target = resolved.get(column);
            if (target != null) {
                return target;
            }
            ExtColumns.Resolution r = ExtColumns.resolve(List.of(column), store);
            if (!r.unknown().isEmpty()) {
                throw new BizException(BacktestErrors.PARAM_INVALID,
                        "扩展字段数据不可用: " + r.unknown().get(0)
                                + " — 检查扩展数据是否已拉取、字段是否仍存在");
            }
            target = r.known().get(column);
            resolved.put(column, target);
            return target;
        }

        /** 分区日期集（升序 memo；entry_filters 门与合成列取值共用）。 */
        List<String> partitions(String configId) {
            return partitionsByConfig.computeIfAbsent(configId, store::partitionDates);
        }

        /** 个股级分区切片（symbol → 行，末行胜）；分区缺席 → null。 */
        Map<String, Map<String, Object>> symbolSlice(String configId, LocalDate day) {
            if (day == null || !partitions(configId).contains(day.toString())) {
                return null;
            }
            return slice(configId, day).bySymbol();
        }

        /** 市场级分区末行；分区缺席 → null。 */
        Map<String, Object> marketRow(String configId, LocalDate day) {
            if (day == null || !partitions(configId).contains(day.toString())) {
                return null;
            }
            return slice(configId, day).marketRow();
        }

        private Slice slice(String configId, LocalDate day) {
            String key = configId + "|" + day;
            Slice cached = slices.get(key);
            if (cached != null) {
                return cached;
            }
            Slice built = buildSlice(configId, day);
            slices.put(key, built);
            return built;
        }

        private Slice buildSlice(String configId, LocalDate day) {
            boolean marketLevel = store.get(configId)
                    .map(c -> c.raw().path("market_level").asBoolean(false)).orElse(false);
            Map<String, Map<String, Object>> bySymbol = marketLevel ? Map.of() : new LinkedHashMap<>();
            Map<String, Object> marketRow = null;
            for (Map<String, Object> row : store.readRows(configId, "timeseries", day.toString())) {
                if (marketLevel) {
                    marketRow = row;   // 末行胜（上游 tail(1) 同语义）
                    continue;
                }
                Object symbol = row.get("symbol");
                if (symbol != null) {
                    bySymbol.put(String.valueOf(symbol), row);
                }
            }
            return new Slice(Map.copyOf(bySymbol), marketRow);
        }

        private record Slice(Map<String, Map<String, Object>> bySymbol,
                             Map<String, Object> marketRow) {
        }
    }

    // ── entry_filters 门 ──────────────────────────────────────────────

    /** 装门期解析完成的规则（表/字段/dtype/阈值已核——闭包内只做取值比较）。 */
    private record ResolvedRule(BacktestEntryFilters.Condition raw, String configId,
                                String label, String field, boolean stringDtype,
                                Double threshold) {
    }

    /**
     * entry_filters → 领域门（{@code StrategyBacktestService.StrategyBacktestRequest.ExtEntryGate} 缝实现）。
     * 装门期语义校验 loud：表存在且为时序、market_level 与通道匹配、字段声明在册、
     * dtype-操作符匹配、数值阈值有限（上游 entry_filtering._conditions 同组文案）。
     *
     * <p><b>市场级规则全域预评估（上游 apply_matrix_entry_filter 同口径）</b>：
     * 上游在<b>全部正式交易日</b>上跑 market_pass（{@code dates.filter(formal)}），
     * 因此区间内任一入场日的上一交易日分区缺失都会 loud——与本仓行级惰性求值
     * 不同（行级只在有入场候选时触发）。若按行级，无候选日的缺数据会静默通过，
     * 与「市场级缺数据必须可见」的上游纪律背离。故装门期按 [start, end] 全域
     * 预评估市场级规则，把「日期 → 放行」解析成表；闭包内只查表。
     *
     * <p>两个日期域刻意分开（上游 calendar 的 {@code lower = start - 32d} 同职能）：
     * 预评估域 = 正式区间；「上一交易日」查表域 = 面板全轴（含区间前的预热段），
     * 否则区间首日的上一交易日会被误判为缺失。
     *
     * @param tradingAxis 回测面板交易日轴（上一交易日来源——enriched 分区轴即
     *                    交易日轴，与上游 XSHG 日历同职能）
     * @param start       正式区间起点（市场级预评估域下界）
     * @param end         正式区间终点（市场级预评估域上界）
     */
    public StrategyBacktestService.StrategyBacktestRequest.ExtEntryGate gate(
            BacktestEntryFilters.EntryFilters filters, NavigableSet<LocalDate> tradingAxis,
            LocalDate start, LocalDate end) {
        List<ResolvedRule> market = resolveRules(filters.market(), true);
        List<ResolvedRule> stocks = resolveRules(filters.stocks(), false);
        ExtRunIndex idx = index();
        // 上游 frame.is_empty() 分支：表在回测区间内零分区 → loud（否则静默全 false）
        requirePartitionsInWindow(idx, filters.market(), start, end);
        requirePartitionsInWindow(idx, filters.stocks(), start, end);
        // 市场级全域预评估：正式区间内每个交易日都裁决一次（缺席 loud 在此暴露）
        Map<LocalDate, Boolean> marketByDate = new HashMap<>();
        for (LocalDate day : tradingAxis.subSet(start, true, end, true)) {
            marketByDate.put(day, marketAllowsAll(idx, market, day, tradingAxis));
        }
        return (symbol, entryDate) -> {
            if (!market.isEmpty() && !marketByDate.getOrDefault(entryDate, false)) {
                return false;
            }
            for (ResolvedRule rule : stocks) {
                if (!stockAllows(idx, rule, symbol, entryDate)) {
                    return false;
                }
            }
            return true;
        };
    }

    /** 市场级规则组逐日裁决（首条否决即 false；缺数据 loud 由 marketAllows 抛）。 */
    private boolean marketAllowsAll(ExtRunIndex idx, List<ResolvedRule> market, LocalDate entryDate,
                                    NavigableSet<LocalDate> tradingAxis) {
        for (ResolvedRule rule : market) {
            if (!marketAllows(idx, rule, entryDate, tradingAxis)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 表在回测区间内至少一个分区（上游 {@code frame.is_empty()} →
     * 「扩展表「X」在回测区间内没有历史数据」同文案）：零分区意味着所有规则
     * 恒 false，静默空结果比报错更难排查。
     */
    private void requirePartitionsInWindow(ExtRunIndex idx,
                                          List<BacktestEntryFilters.Condition> conditions,
                                          LocalDate start, LocalDate end) {
        for (BacktestEntryFilters.Condition c : conditions) {
            boolean any = false;
            for (String day : idx.partitions(c.tableId())) {
                LocalDate parsed = LocalDate.parse(day);
                if (!parsed.isBefore(start) && !parsed.isAfter(end)) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                String label = store.get(c.tableId())
                        .map(cfg -> cfg.raw().path("label").asText(c.tableId()))
                        .orElse(c.tableId());
                throw new BizException(BacktestErrors.PARAM_INVALID,
                        "扩展表「" + label + "」在回测区间内没有历史数据");
            }
        }
    }

    /** 通道规则解析：表/字段/dtype/阈值语义校验（loud，上游同组文案）。 */
    private List<ResolvedRule> resolveRules(List<BacktestEntryFilters.Condition> conditions,
                                            boolean marketChannel) {
        List<ResolvedRule> out = new ArrayList<>(conditions.size());
        for (BacktestEntryFilters.Condition c : conditions) {
            ExtDataStore.ExtConfigData config = store.get(c.tableId()).orElse(null);
            if (config == null || !"timeseries".equals(config.mode())
                    || config.raw().path("market_level").asBoolean(false) != marketChannel) {
                throw new BizException(BacktestErrors.PARAM_INVALID,
                        "扩展时序表「" + c.tableId() + "」不可用，请选择匹配的数据范围");
            }
            String label = config.raw().path("label").asText(c.tableId());
            String dtype = null;
            for (var f : config.raw().path("fields")) {
                if (c.field().equals(f.path("name").asText())) {
                    dtype = f.path("dtype").asText("");
                    break;
                }
            }
            if (dtype == null) {
                throw new BizException(BacktestErrors.PARAM_INVALID,
                        "扩展表「" + label + "」的字段「" + c.field() + "」没有可用历史数据");
            }
            boolean stringDtype = "string".equals(dtype);
            Double threshold = null;
            if (stringDtype) {
                if (!BacktestEntryFilters.STRING_OPS.contains(c.op())) {
                    throw new BizException(BacktestErrors.PARAM_INVALID,
                            "文本字段「" + c.field() + "」请选择等于、不等于或包含");
                }
            } else if ("float".equals(dtype) || "int".equals(dtype)) {
                if (!BacktestEntryFilters.NUMERIC_OPS.contains(c.op())) {
                    throw new BizException(BacktestErrors.PARAM_INVALID,
                            "扩展字段「" + c.field() + "」不支持所选比较方式");
                }
                try {
                    threshold = Double.parseDouble(c.value());
                } catch (NumberFormatException e) {
                    throw new BizException(BacktestErrors.PARAM_INVALID,
                            "扩展字段「" + c.field() + "」需要有效数值");
                }
                if (!Double.isFinite(threshold)) {
                    throw new BizException(BacktestErrors.PARAM_INVALID,
                            "扩展字段「" + c.field() + "」需要有限数值");
                }
            } else {
                throw new BizException(BacktestErrors.PARAM_INVALID,
                        "扩展字段「" + c.field() + "」不支持所选比较方式");
            }
            out.add(new ResolvedRule(c, c.tableId(), label, c.field(), stringDtype, threshold));
        }
        return List.copyOf(out);
    }

    /** 市场级规则：上一交易日分区（上游 previous_date join 同口径）；缺席 loud。 */
    private boolean marketAllows(ExtRunIndex idx, ResolvedRule rule, LocalDate entryDate,
                                 NavigableSet<LocalDate> tradingAxis) {
        LocalDate predecessor = tradingAxis.lower(entryDate);
        if (predecessor == null) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "市场交易日历缺少 " + entryDate + " 的上一交易日");
        }
        Map<String, Object> row = idx.marketRow(rule.configId(), predecessor);
        String cell = row == null ? null : cellValue(row, rule.field());
        if (cell == null) {
            throw new BizException(BacktestErrors.PARAM_INVALID,
                    "扩展表「" + rule.label() + "」缺少 " + predecessor + " 在 " + entryDate
                            + " 入场前可用的市场数据");
        }
        return compare(rule, cell);
    }

    /** 个股级规则：决策日分区精确 PIT；缺席/缺格 fail-closed false。 */
    private boolean stockAllows(ExtRunIndex idx, ResolvedRule rule, String symbol,
                                LocalDate entryDate) {
        Map<String, Map<String, Object>> bySymbol = idx.symbolSlice(rule.configId(), entryDate);
        Map<String, Object> row = bySymbol == null ? null : bySymbol.get(symbol);
        String cell = row == null ? null : cellValue(row, rule.field());
        return cell != null && compare(rule, cell);
    }

    /** dtype 无关取格：null/空串 → null（该格缺失——数值侧 toDouble、字符串侧不命中）。 */
    private static String cellValue(Map<String, Object> row, String field) {
        Object raw = row.get(field);
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() ? null : text;
    }

    private boolean compare(ResolvedRule rule, String cell) {
        if (rule.stringDtype()) {
            return switch (rule.raw().op()) {
                case "==" -> cell.equals(rule.raw().value());
                case "!=" -> !cell.equals(rule.raw().value());
                case "contains" -> cell.contains(rule.raw().value());
                default -> false;
            };
        }
        Double value = toDouble(cell);
        if (value == null) {
            return false;
        }
        Double threshold = rule.threshold();
        return switch (rule.raw().op()) {
            case ">" -> value > threshold;
            case ">=" -> value >= threshold;
            case "<" -> value < threshold;
            case "<=" -> value <= threshold;
            case "==" -> value.doubleValue() == threshold.doubleValue();
            case "!=" -> value.doubleValue() != threshold.doubleValue();
            default -> false;
        };
    }

    // ── 小工具 ────────────────────────────────────────────────────────

    /** 非数值/空/null → null（fail-closed，ExtEvaluationContext.toDouble 同口径）。 */
    static Double toDouble(Object value) {
        if (value == null) {
            return null;
        }
        try {
            double d = Double.parseDouble(String.valueOf(value).trim());
            return Double.isFinite(d) ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
