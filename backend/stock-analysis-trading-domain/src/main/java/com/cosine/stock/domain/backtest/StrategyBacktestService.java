package com.cosine.stock.domain.backtest;

import com.cosine.stock.domain.signal.EntryOverlay;
import com.cosine.stock.domain.signal.SignalConditionEvaluator;
import com.cosine.stock.domain.strategy.BuiltinStrategy;
import com.cosine.stock.domain.strategy.CompositeMerge;
import com.cosine.stock.domain.strategy.CompositeStrategy;
import com.cosine.stock.domain.strategy.CrossSectionalStrategy;
import com.cosine.stock.domain.strategy.StrategyBar;
import com.cosine.stock.domain.strategy.StrategyMetaCatalog;
import com.cosine.stock.domain.strategy.StrategyParams;
import com.cosine.stock.domain.strategy.StrategyRegistry;
import com.cosine.stock.domain.strategy.StrategyScorer;
import com.cosine.stock.domain.strategy.StrategySignal;
import com.cosine.stock.domain.strategy.StrategyWindow;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 策略回测编排核心（移植 TSP strategy.py {@code StrategyBacktestService} 的
 * 「信号加载 → 掩码合并 → 矩阵构建 → 引擎执行」纯 Java 段）。
 *
 * <p>编排管线（TSP run() 的矩阵准备段镜像）：
 * <ol>
 *   <li><b>信号加载</b>：registry fail-closed 解析策略 id，逐日「截至当日前缀窗口」
 *       评估（{@link StrategyWindow} 有效 bar 语义；截面策略按 symbol 升序整日截面），
 *       产 {@code signal_{id}} entry/exit 命名布尔列 + score 列——信号在<b>全量面板</b>
 *       （含预热段）上计算（TSP formal_range 排除语义的前半段）；</li>
 *   <li><b>模拟域过滤</b>：请求携带 {@link Range}（模拟域 [start, sim_end]，null = 全域）
 *       时，在信号计算<b>之后</b>按日期过滤面板行与信号掩码——对齐 TSP 信号全量评估后
 *       以 {@code formal_range}/{@code sim_range} 排除预热段（strategy.py L1559/L1571）；
 *       锁标志参考链从 start 起重建（TSP build_market_matrix 作用于过滤后 sim_panel 同
 *       语义）；</li>
 *   <li><b>掩码合并</b>：{@link SignalMaskBuilder#merge}——多策略 entry/exit 列逐列 OR
 *       （{@code signal_}/{@code csg_} 前缀规则）；合并后逐行过扩展入场门
 *       （{@link ExtEntryGate}，M142 entry_filters——overlay 已在信号加载期逐策略
 *       AND 进各自 entry 列）；</li>
 *   <li><b>锁标志现算</b>：{@link LimitLockFlags#compute}（PriceLimits + ST 名称口径 +
 *       创业板 2020-08-24 前回溯 10% + close/raw_close <b>除权双序列</b>参考价——除权日
 *       参考价 = 前复权昨收 ÷ 当日复权比（交易所除权参考价还原，TSP matrix.py
 *       L2222-2237 修复口径），矩阵构建期行为——非 enriched 落盘列）；
 *       票 03 接线：StrategyBar 携带 close（前复权）+ rawClose()（未复权）双序列，
 *       除权日（复权比跳变 &gt; 1e-6）参考价按上述公式还原；</li>
 *   <li><b>score/参考列物化</b>：score 缺省 0（TSP {@code nan_to_num} 口径）、
 *       ma5/ma10/ma20 参考列（{@code build_market_matrix} 固定请求 field_columns
 *       {@code {"score","ma5","ma10","ma20"}}；矩阵构建期代数剔除当根收盘
 *       {@code (window×maN − close)/(window−1)}，#388 口径）；</li>
 *   <li><b>矩阵 + 引擎</b>：{@link MarketMatrixBuilder#build}（信号右移根数由成交口径
 *       推导：open_t+1 → 1、close_t → 0）→ {@link BacktestEngine} portfolio /
 *       independent 双路径 → {@link SimResult}（曲线/逐笔/per-symbol 由
 *       {@link SimulationOptions} 物化开关控制）；进度回调与取消标志（票 03 SSE/可中断
 *       注册表消费）直通引擎。</li>
 * </ol>
 *
 * <p>分层边界：本类为纯 Java（无 IO/Spring）——enriched/instruments 数据装载属 app 层
 * 编排（票 03 接 HTTP）。TSP 的 candidate filter 层、regime 过滤、benchmark 曲线与因子
 * 归因装配依赖行情仓库/指数数据，不在纯 Java 边界内（后续票接线）。
 */
public final class StrategyBacktestService {

    /** 策略回测路径（TSP mode=position/full 的编排语义名）。 */
    public enum Path {
        /** 账户级组合撮合（{@code simulate_market_matrix}，TSP 默认）。 */
        PORTFOLIO,
        /** 候选独立执行（{@code simulate_independent_market_matrix}）。 */
        INDEPENDENT
    }

    /**
     * 数据面：per-symbol 有效 bar 序列（升序、停牌日缺席）+ instruments 名称表
     * （ST 风险警示判定与矩阵名列来源；名称缺失记空串）。
     */
    public record PanelData(Map<String, List<StrategyBar>> barsBySymbol,
                            Map<String, String> names,
                            PriceBasis priceBasis,
                            Map<String, Map<LocalDate, Double>> scales) {

        /** 兼容构造（qfq 口径、无 scale 列）：既有调用方与测试零改动。 */
        public PanelData(Map<String, List<StrategyBar>> barsBySymbol,
                         Map<String, String> names) {
            this(barsBySymbol, names, PriceBasis.QFQ, Map.of());
        }

        public PanelData {
            priceBasis = priceBasis == null ? PriceBasis.QFQ : priceBasis;
            scales = scales == null ? Map.of() : Map.copyOf(scales);
            barsBySymbol = barsBySymbol == null ? Map.of() : Map.copyOf(barsBySymbol);
            if (names == null) {
                names = Map.of();
            } else {
                Map<String, String> normalized = new LinkedHashMap<>();
                names.forEach((key, value) -> normalized.put(key, value == null ? "" : value));
                names = Map.copyOf(normalized);
            }
        }
    }

    /**
     * 编排请求（builder 装配；entry/exit 策略 id 列表即掩码合并的信号名清单，
     * 裸 id 经 {@code signal_} 前缀规则解析为列名）。
     *
     * @param range 模拟域 [start, end]（双端闭区间；null = 全域）——TSP formal_range/
     *              sim_range 参数位：信号在全量面板评估，模拟仅取区间内行
     */
    public record StrategyBacktestRequest(
            PanelData data,
            StrategyRegistry registry,
            List<String> entryStrategies,
            List<String> exitStrategies,
            Map<String, StrategyParams> params,
            Range range,
            Path path,
            Integer rawCandidates,
            MatcherConfig matcher,
            SimulationOptions options,
            BacktestEngine.MinuteFillLoader minuteFillLoader,
            CompositeLookup compositeLookup,
            CustomSignalLookup customSignalLookup,
            Map<String, Map<String, Object>> scoringOverrides,
            Map<String, EntryOverlay> entryOverlays,
            ExtLookup extLookup,
            ExtEntryGate extEntryGate) {

        /**
         * composite 组合解析缝（P2d：app 层注入 {@code store::find}；返回 null =
         * 非 composite id，走 registry builtin 路径）。domain 不持有组合存储面，
         * 纯 Java 边界不破。
         */
        @FunctionalInterface
        public interface CompositeLookup {
            CompositeStrategy lookup(String id);
        }

        /**
         * 扩展列取值缝（M142，上游 {@code attach_matrix_ext_fields} 的惰性对偶）：
         * overlay / csg_ 条件引用 {@code ext_} 合成列时，domain 逐 (列, 标的,
         * 截面日) 向 app 层要值——app 层实现负责严格 PIT（分区恰为截面日）与
         * 未知列 loud。NaN = 缺值（条件 fail-closed 不命中，与矩阵路径
         * 「缺失 (标的,日期) 为 NaN」同语义）。null（缺省）= 无扩展引用，
         * 求值走 {@code ExtValues.MISSING} 恒缺。
         */
        @FunctionalInterface
        public interface ExtLookup {
            double value(String column, String symbol, LocalDate asOf);
        }

        /**
         * 扩展入场过滤门缝（M142，上游 {@code entry_filtering.py}
         * {@code apply_matrix_entry_filter} 的行级对偶）：entry_filters 规则
         * （市场级 = 上一交易日分区，个股级 = 决策日当日分区）对合并后 entry
         * 掩码逐行裁决。false = 否决该行入场；市场级数据缺席在实现里 loud 抛
         * （上游同口径），个股级缺席 fail-closed false。null（缺省）= 不过滤。
         */
        @FunctionalInterface
        public interface ExtEntryGate {
            boolean allows(String symbol, LocalDate entryDate);
        }

        public StrategyBacktestRequest {
            entryStrategies = entryStrategies == null ? List.of() : List.copyOf(entryStrategies);
            exitStrategies = exitStrategies == null ? List.of() : List.copyOf(exitStrategies);
            params = params == null ? Map.of() : Map.copyOf(params);
            // 逐策略用户覆盖档（scoring / scoring_replace / scoring_directions 键，
            // checkpoint §三十——上游回测链 effective_scoring(默认, override) 同语义；
            // 缺省空 = 仅 META 种子评分）
            scoringOverrides = scoringOverrides == null ? Map.of() : Map.copyOf(scoringOverrides);
            // 逐策略入场叠加门（M142：M138 登记的 allowsEntry 回测接线；上游
            // 「叠加条件(每策略 overlay 硬过滤)：只 AND 进入场掩码，不影响已持仓
            // 卖出」同语义——composite 自身的 overlay 由 app 层解析时 loud 拒）
            entryOverlays = entryOverlays == null ? Map.of() : Map.copyOf(entryOverlays);
        }

        public static Builder builder() {
            return new Builder();
        }

        /** 可变参构建器（未给字段取缺省：portfolio 路径 + 默认撮合/选项）。 */
        public static final class Builder {
            private PanelData data;
            private StrategyRegistry registry;
            private List<String> entryStrategies = List.of();
            private List<String> exitStrategies = List.of();
            private Map<String, StrategyParams> params = Map.of();
            private Range range;
            private Path path = Path.PORTFOLIO;
            private Integer rawCandidates;
            private MatcherConfig matcher;
            private SimulationOptions options;
            private BacktestEngine.MinuteFillLoader minuteFillLoader;
            private CompositeLookup compositeLookup;
            private CustomSignalLookup customSignalLookup;
            private Map<String, Map<String, Object>> scoringOverrides = Map.of();
            private Map<String, EntryOverlay> entryOverlays = Map.of();
            private ExtLookup extLookup;
            private ExtEntryGate extEntryGate;

            public Builder data(PanelData data) {
                this.data = data;
                return this;
            }

            public Builder registry(StrategyRegistry registry) {
                this.registry = registry;
                return this;
            }

            public Builder entryStrategies(String... ids) {
                this.entryStrategies = List.of(ids);
                return this;
            }

            public Builder exitStrategies(String... ids) {
                this.exitStrategies = List.of(ids);
                return this;
            }

            public Builder params(Map<String, StrategyParams> params) {
                this.params = params;
                return this;
            }

            /** 模拟域 [start, end]（双端闭区间；不设 = 全域，预热段照常进模拟）。 */
            public Builder range(Range range) {
                this.range = range;
                return this;
            }

            public Builder path(Path path) {
                this.path = path;
                return this;
            }

            public Builder rawCandidates(Integer rawCandidates) {
                this.rawCandidates = rawCandidates;
                return this;
            }

            public Builder matcher(MatcherConfig matcher) {
                this.matcher = matcher;
                return this;
            }

            public Builder options(SimulationOptions options) {
                this.options = options;
                return this;
            }

            /** 分钟K注入缝（minute_fill 数据面；缺省 null = 无分钟数据 → 退日K口径）。 */
            public Builder minuteFillLoader(BacktestEngine.MinuteFillLoader loader) {
                this.minuteFillLoader = loader;
                return this;
            }

            /** composite 组合解析缝（缺省 null = 全 builtin 请求，组合路径不激活）。 */
            public Builder compositeLookup(CompositeLookup lookup) {
                this.compositeLookup = lookup;
                return this;
            }

            /** csg_ 自定义信号解析缝（缺省 null = 请求不带 csg_ 引用时照常）。 */
            public Builder customSignalLookup(CustomSignalLookup lookup) {
                this.customSignalLookup = lookup;
                return this;
            }

            /**
             * 逐策略评分覆盖档（策略 id → 覆盖 Map；scoring / scoring_replace /
             * scoring_directions 键，checkpoint §三十）。缺省空 = 仅 META 种子评分
             * （上游 effective_scoring(meta.scoring, overrides) 的 override 位）。
             */
            public Builder scoringOverrides(Map<String, Map<String, Object>> overrides) {
                this.scoringOverrides = overrides == null ? Map.of() : overrides;
                return this;
            }

            /** 逐策略入场叠加门（策略 id → overlay；M142 回测接线）。 */
            public Builder entryOverlays(Map<String, EntryOverlay> overlays) {
                this.entryOverlays = overlays == null ? Map.of() : overlays;
                return this;
            }

            /** 扩展列取值缝（overlay / csg_ 条件的 ext_ 引用；缺省 null = 恒缺）。 */
            public Builder extLookup(ExtLookup lookup) {
                this.extLookup = lookup;
                return this;
            }

            /** 扩展入场过滤门（entry_filters；缺省 null = 不过滤）。 */
            public Builder extEntryGate(ExtEntryGate gate) {
                this.extEntryGate = gate;
                return this;
            }

            public StrategyBacktestRequest build() {
                if (data == null) {
                    throw new IllegalArgumentException("PanelData is required");
                }
                if (registry == null) {
                    throw new IllegalArgumentException("StrategyRegistry is required");
                }
                return new StrategyBacktestRequest(data, registry, entryStrategies, exitStrategies,
                        params, range, path == null ? Path.PORTFOLIO : path, rawCandidates,
                        matcher, options, minuteFillLoader, compositeLookup, customSignalLookup,
                        scoringOverrides, entryOverlays, extLookup, extEntryGate);
            }
        }
    }

    /** 模拟域（双端闭区间；对齐 TSP formal_range [start, sim_end] 参数位）。 */
    public record Range(LocalDate start, LocalDate end) {

        public Range {
            if (start == null || end == null) {
                throw new IllegalArgumentException("range bounds are required (null = full domain)");
            }
            if (end.isBefore(start)) {
                throw new IllegalArgumentException("range end before start: " + start + " > " + end);
            }
        }

        /** 模拟域内含判定。 */
        public boolean contains(LocalDate date) {
            return !date.isBefore(start) && !date.isAfter(end);
        }
    }

    private StrategyBacktestService() {
    }

    /** 端到端编排：信号加载 → 掩码 → 矩阵 → 引擎 → {@link SimResult}。 */
    public static SimResult run(StrategyBacktestRequest request) {
        return run(request, null, null);
    }

    /**
     * 编排 + 进度/取消直通（票 03 SSE 编排消费：portfolio 约每 20 交易日一报、
     * cancel 置位后引擎在下一检查点退出）。null 回调 = 静默全量执行。
     */
    public static SimResult run(StrategyBacktestRequest request,
                                BacktestEngine.ProgressListener progress,
                                BooleanSupplier cancel) {
        return execute(request, progress, cancel).result();
    }

    /** 矩阵准备段（app 层复用/测试检视：锁标志、score、参考列都可经矩阵验证）。 */
    public static MarketMatrix prepareMatrix(StrategyBacktestRequest request) {
        return execute(request, null, null).matrix();
    }

    private record Execution(MarketMatrix matrix, SimResult result) {
    }

    private static Execution execute(StrategyBacktestRequest request,
                                     BacktestEngine.ProgressListener progress,
                                     BooleanSupplier cancel) {
        MatcherConfig matcher = request.matcher() != null
                ? request.matcher() : MatcherConfig.defaults();
        SimulationOptions options = request.options() != null
                ? request.options() : SimulationOptions.DEFAULT;

        // 1. 信号加载：逐日评估全部涉及策略 → 命名布尔列 + score 列（全量面板，含预热段）
        PanelData data = request.data();
        if (data.barsBySymbol().isEmpty()) {
            throw new IllegalArgumentException("PanelData requires at least one symbol");
        }
        List<Row> rows = flattenRows(data);
        int rowCount = rows.size();
        SignalColumns columns = loadSignals(request, rows);

        // 1b. 模拟域过滤（TSP formal_range/sim_range：信号全量评估后排除预热段；
        // 锁标志参考链在过滤后的面板上重建——TSP build_market_matrix 作用于 sim_panel 同语义）
        if (request.range() != null) {
            Range range = request.range();
            IntList keep = new IntList(rowCount);
            for (int i = 0; i < rowCount; i++) {
                if (range.contains(rows.get(i).bar.date())) {
                    keep.add(i);
                }
            }
            rows = subsetRows(rows, keep);
            columns = subsetColumns(columns, keep, rows.size());
        }
        rowCount = rows.size();

        // 2. 掩码合并（entry/exit 各自列空间，同名列不互撞）
        boolean[] mergedEntry = SignalMaskBuilder.merge(columns.entry(), request.entryStrategies(),
                rowCount);
        boolean[] mergedExit = SignalMaskBuilder.merge(columns.exit(), request.exitStrategies(),
                rowCount);

        // 2b. 扩展入场过滤门（M142，上游 entry_filtering.apply_matrix_entry_filter
        // 行级对偶：overlay 之后 AND 进 entry；仅裁 entry 候选格——无格日不触发
        // 门求值，市场级数据缺席的 loud 检查由门实现按需抛出）
        if (request.extEntryGate() != null) {
            for (int i = 0; i < rowCount; i++) {
                if (mergedEntry[i] && !request.extEntryGate()
                        .allows(rows.get(i).symbol, rows.get(i).bar.date())) {
                    mergedEntry[i] = false;
                }
            }
        }

        // 3. 涨跌停锁现算（close 前复权 + raw_close 未复权双序列 + PriceLimits + ST 名称口径）
        double[] closes = new double[rowCount];
        double[] raws = new double[rowCount];
        for (int i = 0; i < rowCount; i++) {
            closes[i] = rows.get(i).bar.close();
            raws[i] = rows.get(i).bar.rawClose();
        }
        LimitLockFlags locks = LimitLockFlags.compute(rowSymbols(rows), rowDates(rows),
                closes, raws, rowNames(rows));

        // 4. 面板装配：merged 掩码 + 命名列（信号编码）+ score/ma 参考列物化
        BacktestPanel panel = assemblePanel(rows, columns, mergedEntry, mergedExit, locks, data);
        int entryDelay = matcher.entryFill() == MatcherConfig.FillPolicy.OPEN_T_PLUS_1 ? 1 : 0;
        int exitDelay = matcher.exitFill() == MatcherConfig.FillPolicy.OPEN_T_PLUS_1 ? 1 : 0;
        // signal_next_minute 出场：出场信号格参考列用反解触发线覆写（minute_exit_trigger）
        boolean minuteExitTrigger =
                matcher.exitFill() == MatcherConfig.FillPolicy.SIGNAL_NEXT_MINUTE;
        MarketMatrix matrix = MarketMatrixBuilder.build(panel, entryDelay, exitDelay,
                minuteExitTrigger);

        // 5. 引擎执行（进度/取消直通 + minute_fill 分钟K注入）
        SimResult result;
        if (request.path() == Path.INDEPENDENT) {
            int rawCandidates = request.rawCandidates() != null
                    ? request.rawCandidates() : countTrue(mergedEntry);
            result = new BacktestEngine().simulateIndependentMarketMatrix(
                    matrix, rawCandidates, matcher, options, progress, cancel,
                    request.minuteFillLoader());
        } else {
            result = new BacktestEngine().simulateMarketMatrix(matrix, matcher, options,
                    progress, cancel, request.minuteFillLoader());
        }
        return new Execution(matrix, result);
    }

    // ── 模拟域过滤（formal_range 排除预热段） ───────────────────────── */

    /** 轻量可增长 int 列表（java.util.List<Integer> 装箱开销避免，行数可达数十万）。 */
    private static final class IntList {
        private int[] values;
        private int size;

        IntList(int capacity) {
            values = new int[Math.max(capacity, 8)];
        }

        void add(int value) {
            if (size == values.length) {
                values = Arrays.copyOf(values, values.length * 2);
            }
            values[size++] = value;
        }
    }

    private static List<Row> subsetRows(List<Row> rows, IntList keep) {
        List<Row> out = new ArrayList<>(keep.size);
        for (int i = 0; i < keep.size; i++) {
            out.add(rows.get(keep.values[i]));
        }
        return out;
    }

    private static SignalColumns subsetColumns(SignalColumns columns, IntList keep, int newSize) {
        Map<String, boolean[]> entry = new LinkedHashMap<>();
        for (Map.Entry<String, boolean[]> e : columns.entry().entrySet()) {
            entry.put(e.getKey(), subset(e.getValue(), keep, newSize));
        }
        Map<String, boolean[]> exit = new LinkedHashMap<>();
        for (Map.Entry<String, boolean[]> e : columns.exit().entrySet()) {
            exit.put(e.getKey(), subset(e.getValue(), keep, newSize));
        }
        if (columns.attribution().isEmpty()) {
            return SignalColumns.of(entry, exit, subset(columns.score(), keep, newSize));
        }
        Map<String, Map<String, boolean[]>> attribution = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, boolean[]>> e : columns.attribution().entrySet()) {
            Map<String, boolean[]> overlays = new LinkedHashMap<>();
            for (Map.Entry<String, boolean[]> overlay : e.getValue().entrySet()) {
                overlays.put(overlay.getKey(), subset(overlay.getValue(), keep, newSize));
            }
            attribution.put(e.getKey(), overlays);
        }
        return new SignalColumns(entry, exit, subset(columns.score(), keep, newSize), attribution);
    }

    private static boolean[] subset(boolean[] source, IntList keep, int newSize) {
        boolean[] out = new boolean[newSize];
        for (int i = 0; i < keep.size; i++) {
            out[i] = source[keep.values[i]];
        }
        return out;
    }

    private static double[] subset(double[] source, IntList keep, int newSize) {
        double[] out = new double[newSize];
        for (int i = 0; i < keep.size; i++) {
            out[i] = source[keep.values[i]];
        }
        return out;
    }

    // ── 信号加载 ──────────────────────────────────────────────────────

    /** 长表行（构建期内部态）：bar 引用 + 标的名称。 */
    private static final class Row {
        final String symbol;
        final String name;
        final StrategyBar bar;

        Row(String symbol, String name, StrategyBar bar) {
            this.symbol = symbol;
            this.name = name;
            this.bar = bar;
        }
    }

    /** 行序 = (date, symbol) 升序（矩阵轴序同构，确定性输出）；重复 (date,symbol) 行 fail-closed。 */
    private static List<Row> flattenRows(PanelData data) {
        TreeMap<LocalDate, TreeMap<String, StrategyBar>> grid = new TreeMap<>();
        for (Map.Entry<String, List<StrategyBar>> entry : data.barsBySymbol().entrySet()) {
            for (StrategyBar bar : entry.getValue()) {
                StrategyBar previous = grid.computeIfAbsent(bar.date(), k -> new TreeMap<>())
                        .putIfAbsent(entry.getKey(), bar);
                if (previous != null) {
                    // fail-closed：重复行在面板构建期拒重（MarketMatrixBuilder 同纪律），
                    // 静默覆盖会让数据缺陷产错果不报错
                    throw new IllegalArgumentException("duplicate (date, symbol) bar: "
                            + entry.getKey() + "@" + bar.date());
                }
            }
        }
        List<Row> rows = new ArrayList<>();
        for (TreeMap<String, StrategyBar> day : grid.values()) {
            for (Map.Entry<String, StrategyBar> cell : day.entrySet()) {
                rows.add(new Row(cell.getKey(),
                        data.names().getOrDefault(cell.getKey(), ""), cell.getValue()));
            }
        }
        return rows;
    }

    /**
     * 全部涉及策略的信号加载产物：entry/exit 命名列 + score 物化列。
     * {@code attribution}：组合 id → （{@code composite:{child}} → 覆盖列）——
     * 组合 entry 的逐子归因列（checkpoint §三十一，上游 composite.py
     * entry_signal_code 首命中子编码同语义）；矩阵编码期组合命名列由此替换。
     */
    private record SignalColumns(Map<String, boolean[]> entry, Map<String, boolean[]> exit,
                                 double[] score,
                                 Map<String, Map<String, boolean[]>> attribution) {

        static SignalColumns of(Map<String, boolean[]> entry, Map<String, boolean[]> exit,
                                double[] score) {
            return new SignalColumns(entry, exit, score, Map.of());
        }
    }

    /**
     * 逐日前缀窗口评估（窗口按 symbol 升序、末日对齐——截面策略资产轴序语义；
     * 截面/单标的分派与 StrategySignalsGoldenTest 同款）。
     * score 列 = entry 清单序首个评分策略的当日分（缺省 0，TSP nan_to_num 口径；
     * composite 组合按其在 entry 清单中的位置以融合分参与首胜竞争）。
     *
     * <p>composite 解析（{@link CompositeLookup}）：组合 id 不走 builtin 评估，
     * 展开 children（叶子、禁止嵌套）逐日评估后经 {@link CompositeMerge} 合并
     * 回填组合命名列（entry 并/交、exit 来源投影、score 排名归一加权）。
     */
    private static SignalColumns loadSignals(StrategyBacktestRequest request, List<Row> rows) {
        List<String> involved = new ArrayList<>(request.entryStrategies());
        for (String id : request.exitStrategies()) {
            if (!involved.contains(id)) {
                involved.add(id);
            }
        }
        // 组合展开：involved 序保持（children 插在其组合位后，去重）；叶子才可入
        Map<String, CompositeStrategy> composites = new LinkedHashMap<>();
        List<String> expanded = new ArrayList<>();
        for (String id : involved) {
            CompositeStrategy combo = request.compositeLookup() != null
                    ? request.compositeLookup().lookup(id) : null;
            expanded.add(id);
            if (combo == null) {
                continue;
            }
            composites.put(id, combo);
            for (CompositeStrategy.Child child : combo.children()) {
                String cid = child.strategyId();
                if (request.compositeLookup().lookup(cid) != null) {
                    // 上游两阶段引用校验同款：composite 子策略必须是叶子
                    throw new IllegalArgumentException(
                            "composite must not nest composite children: " + cid);
                }
                if (!expanded.contains(cid)) {
                    expanded.add(cid);
                }
            }
        }
        Map<String, BuiltinStrategy> strategies = new LinkedHashMap<>();
        Map<String, StrategyParams> params = new HashMap<>();
        Map<String, CustomSignalLookup.CustomSignal> customSignals = new LinkedHashMap<>();
        for (String id : expanded) {
            CompositeStrategy combo = composites.get(id);
            StrategyParams resolved = request.params().get(id);
            if (combo != null) {
                params.put(id, resolved != null
                        ? resolved : StrategyParams.defaults(combo.paramsSchema()));
            } else if (id.startsWith("csg_")) {
                // csg_ 自定义信号（checkpoint §二十一）：解析缝取声明式定义，逐窗口求值
                CustomSignalLookup.CustomSignal custom = request.customSignalLookup() == null
                        ? null : request.customSignalLookup().lookup(id);
                if (custom == null) {
                    throw new IllegalArgumentException("unknown custom signal id: " + id);
                }
                customSignals.put(id, custom);
            } else {
                BuiltinStrategy strategy = request.registry().get(id); // fail-closed
                strategies.put(id, strategy);
                params.put(id, resolved != null
                        ? resolved : StrategyParams.defaults(strategy.paramsSchema()));
            }
        }
        int rowCount = rows.size();
        Map<String, boolean[]> entryColumns = new LinkedHashMap<>();
        Map<String, boolean[]> exitColumns = new LinkedHashMap<>();
        // 组合逐子归因覆盖列（combo id → composite:{child} → overlay），§三十一
        Map<String, Map<String, boolean[]>> attribution = new LinkedHashMap<>();
        for (String id : expanded) {
            entryColumns.put(SignalMaskBuilder.resolveColumnName(id), new boolean[rowCount]);
            exitColumns.put(SignalMaskBuilder.resolveColumnName(id), new boolean[rowCount]);
        }
        // 逐 id score 捕获（组合融合分子需要；面板 score 在合并后按首胜物化）
        Map<String, double[]> scoreById = new LinkedHashMap<>();
        Map<String, boolean[]> scoreWrittenById = new LinkedHashMap<>();
        for (String id : expanded) {
            double[] idScore = new double[rowCount];
            scoreById.put(id, idScore);
            scoreWrittenById.put(id, new boolean[rowCount]);
        }
        double[] score = new double[rowCount];
        boolean[] scoreWritten = new boolean[rowCount];

        // META 截面评分预解析（checkpoint §三十；上游回测链 scoring = effective_
        // scoring(meta.scoring, overrides) + effective_scoring_directions 同语义）：
        // 仅编目 builtin 接线——未编目（research/测试自定义）与 csg_ 沿用信号自带分
        // 缺省（上游 fallback=signals.score 分支），组合子经真分子喂排名融合
        Map<String, Map<String, Double>> metaScoringById = new LinkedHashMap<>();
        Map<String, Map<String, String>> metaDirectionsById = new LinkedHashMap<>();
        for (Map.Entry<String, BuiltinStrategy> e : strategies.entrySet()) {
            String id = e.getKey();
            var meta = StrategyMetaCatalog.metaFor(id);
            Map<String, Double> effective = StrategyScorer.effectiveScoring(
                    meta == null ? Map.of() : meta.scoring(),
                    request.scoringOverrides().get(id));
            if (!effective.isEmpty()) {
                metaScoringById.put(id, effective);
                metaDirectionsById.put(id, StrategyScorer.scoringDirections(
                        request.scoringOverrides().get(id)));
            }
        }

        // 预备：per-symbol bar 列表（行序已按 date 升序）+ date → 位置（窗口前缀切片）
        Map<String, List<StrategyBar>> barsBySymbol = groupBars(rows);
        Map<String, Map<LocalDate, Integer>> positionBySymbol = new HashMap<>();
        for (Map.Entry<String, List<StrategyBar>> entry : barsBySymbol.entrySet()) {
            Map<LocalDate, Integer> positions = new HashMap<>();
            List<StrategyBar> bars = entry.getValue();
            for (int i = 0; i < bars.size(); i++) {
                positions.put(bars.get(i).date(), i);
            }
            positionBySymbol.put(entry.getKey(), positions);
        }

        // 逐日分组行号（行序 (date, symbol) 升序 → 组内天然 symbol 升序）
        Map<LocalDate, List<Integer>> rowsByDate = new LinkedHashMap<>();
        Map<String, List<Integer>> rowIndicesBySymbol = new LinkedHashMap<>();
        for (int row = 0; row < rowCount; row++) {
            rowsByDate.computeIfAbsent(rows.get(row).bar.date(), k -> new ArrayList<>()).add(row);
            rowIndicesBySymbol.computeIfAbsent(rows.get(row).symbol, k -> new ArrayList<>())
                    .add(row);
        }
        for (List<Integer> dayRows : rowsByDate.values()) {
            List<StrategyWindow> windows = new ArrayList<>(dayRows.size());
            for (int row : dayRows) {
                Row r = rows.get(row);
                int pos = positionBySymbol.get(r.symbol).get(r.bar.date());
                windows.add(new StrategyWindow(r.symbol,
                        r.name.isEmpty() ? null : r.name,
                        barsBySymbol.get(r.symbol).subList(0, pos + 1)));
            }
            for (Map.Entry<String, BuiltinStrategy> entry : strategies.entrySet()) {
                String id = entry.getKey();
                BuiltinStrategy strategy = entry.getValue();
                boolean[] entryColumn = entryColumns.get(SignalMaskBuilder.resolveColumnName(id));
                boolean[] exitColumn = exitColumns.get(SignalMaskBuilder.resolveColumnName(id));
                double[] idScore = scoreById.get(id);
                boolean[] idWritten = scoreWrittenById.get(id);
                if (strategy instanceof CrossSectionalStrategy cs) {
                    List<StrategySignal> signals = cs.evaluateCrossSection(windows, params.get(id));
                    if (signals.size() != windows.size()) {
                        // 同序契约防御（CrossSectionalStrategy javadoc 契约的运行期校验）
                        throw new IllegalStateException("cross-sectional strategy " + id
                                + " returned " + signals.size() + " signals for "
                                + windows.size() + " windows");
                    }
                    for (int i = 0; i < signals.size(); i++) {
                        recordSignal(dayRows.get(i), signals.get(i), entryColumn, exitColumn,
                                idScore, idWritten);
                    }
                } else {
                    for (int i = 0; i < windows.size(); i++) {
                        StrategySignal signal = strategy.evaluate(windows.get(i), params.get(id));
                        recordSignal(dayRows.get(i), signal, entryColumn, exitColumn,
                                idScore, idWritten);
                    }
                }
                // META 截面评分回灌（checkpoint §三十；上游矩阵 pipeline 同链语义）：
                // universe = 当日命中集（上游 entry & basic_mask 同口径），
                // scoringValue 统一取值（bar 列 + 受控虚拟域，缺档键省略 = 非有限），
                // scoreRows 截面打分覆写信号分——含 fail-closed 零分行
                // （上游 score[~universe | ~all_finite] = 0；命中行恒写，覆写自带分）
                Map<String, Double> dayScoring = metaScoringById.get(id);
                if (dayScoring != null) {
                    List<Integer> hitRows = new ArrayList<>();
                    List<Map<String, Object>> hitValues = new ArrayList<>();
                    for (int i = 0; i < dayRows.size(); i++) {
                        int row = dayRows.get(i);
                        if (!entryColumn[row]) {
                            continue;
                        }
                        StrategyWindow window = windows.get(i);
                        Map<String, Object> values = new LinkedHashMap<>();
                        for (String field : dayScoring.keySet()) {
                            Double v = StrategyScorer.scoringValue(field, window);
                            if (v != null) {
                                values.put(field, v);
                            }
                        }
                        hitRows.add(row);
                        hitValues.add(values);
                    }
                    if (!hitRows.isEmpty()) {
                        double[] scores = StrategyScorer.scoreRows(hitValues, dayScoring,
                                metaDirectionsById.get(id));
                        for (int j = 0; j < hitRows.size(); j++) {
                            idScore[hitRows.get(j)] = scores[j];
                            idWritten[hitRows.get(j)] = true;
                        }
                    }
                }
            }
            // csg_ 自定义信号求值（checkpoint §二十一）：声明式条件逐窗口布尔，
            // kind 决定 entry/exit 列向；score 恒缺省 0（信号定义不带评分面）。
            // M142：定义引用 ext_ 列时经 {@code extLookup} 缝取当日截面值（app 层
            // 严格 PIT；null 缝 = 恒缺 fail-closed）
            for (Map.Entry<String, CustomSignalLookup.CustomSignal> entry : customSignals.entrySet()) {
                String id = entry.getKey();
                CustomSignalLookup.CustomSignal custom = entry.getValue();
                boolean[] entryColumn = entryColumns.get(SignalMaskBuilder.resolveColumnName(id));
                boolean[] exitColumn = exitColumns.get(SignalMaskBuilder.resolveColumnName(id));
                double[] idScore = scoreById.get(id);
                boolean[] idWritten = scoreWrittenById.get(id);
                for (int i = 0; i < windows.size(); i++) {
                    boolean hit = SignalConditionEvaluator.matches(custom.definition(),
                            windows.get(i), extValues(request, windows.get(i)));
                    if (!hit) {
                        continue;
                    }
                    recordSignal(dayRows.get(i),
                            StrategySignal.of(custom.entryEnabled(), custom.exitEnabled()),
                            entryColumn, exitColumn, idScore, idWritten);
                }
            }

            // 入场叠加门逐策略落位（M142，M138 登记缝接线；上游 strategy.py:1468
            // 「叠加条件(每策略 overlay 硬过滤)：只 AND 进入场掩码，不影响已持仓
            // 卖出」同语义）。逐 (日, 窗口) 委托 allowsEntry（与 csg_ 同核求值，
            // ext_ 引用经 extLookup 缝）；composite 合并列在日循环之后回填，
            // 其自身 overlay 由 app 层解析时 loud 拒，子策略 overlay 先于合并生效。
            for (Map.Entry<String, EntryOverlay> overlay : request.entryOverlays().entrySet()) {
                boolean[] entryColumn =
                        entryColumns.get(SignalMaskBuilder.resolveColumnName(overlay.getKey()));
                if (entryColumn == null) {
                    throw new IllegalArgumentException(
                            "entry overlay for unknown strategy id: " + overlay.getKey());
                }
                for (int i = 0; i < windows.size(); i++) {
                    int row = dayRows.get(i);
                    if (entryColumn[row] && !overlay.getValue()
                            .allowsEntry(windows.get(i), extValues(request, windows.get(i)))) {
                        entryColumn[row] = false;
                    }
                }
            }
        }

        // composite 合并回填（involved 序；children 列已完备）
        for (Map.Entry<String, CompositeStrategy> entry : composites.entrySet()) {
            String id = entry.getKey();
            CompositeStrategy combo = entry.getValue();
            List<boolean[]> childEntries = new ArrayList<>();
            List<boolean[]> childExits = new ArrayList<>();
            List<double[]> childScores = new ArrayList<>();
            double[] weights = new double[combo.children().size()];
            for (int i = 0; i < combo.children().size(); i++) {
                CompositeStrategy.Child child = combo.children().get(i);
                String colName = SignalMaskBuilder.resolveColumnName(child.strategyId());
                boolean[] childEntry = entryColumns.get(colName);
                boolean[] childExit = exitColumns.get(colName);
                if (childEntry == null || childExit == null) {
                    // registry.get 已对未知 id fail-closed；此处防御组合子列缺失
                    throw new IllegalStateException(
                            "composite child column missing: " + child.strategyId());
                }
                childEntries.add(childEntry);
                childExits.add(childExit);
                childScores.add(scoreById.get(child.strategyId()));
                weights[i] = child.weight();
            }
            StrategyParams cp = params.get(id);
            CompositeMerge.MergedSignals merged = CompositeMerge.mergeSignals(rowCount,
                    childEntries, childExits, childScores, weights,
                    cp.string("merge_mode"), cp.integer("min_confirm"),
                    combo.effectiveMaxHold(), rowIndicesBySymbol,
                    new ArrayList<>(rowsByDate.values()));
            entryColumns.put(SignalMaskBuilder.resolveColumnName(id), merged.entry());
            exitColumns.put(SignalMaskBuilder.resolveColumnName(id), merged.exit());
            scoreById.put(id, merged.score());
            scoreWrittenById.put(id, merged.entry());   // 组合有分格 = merged entry 格
            // 逐子归因覆盖列（checkpoint §三十一；上游 composite.py entry_signal_code
            // 「首命中子编码」同语义）：overlay = merged entry 且该子命中——矩阵编码
            // 期组合命名列由此替换（child 序 first-true-wins = 首命中子胜）
            Map<String, boolean[]> overlays = new LinkedHashMap<>();
            for (int i = 0; i < combo.children().size(); i++) {
                String cid = combo.children().get(i).strategyId();
                boolean[] childEntry = childEntries.get(i);
                boolean[] overlay = new boolean[rowCount];
                for (int row = 0; row < rowCount; row++) {
                    overlay[row] = merged.entry()[row] && childEntry[row];
                }
                overlays.put("composite:" + cid, overlay);
            }
            attribution.put(SignalMaskBuilder.resolveColumnName(id), overlays);
        }

        // 面板 score 物化：expanded 序（= entry 清单序在前）首个「有分」策略胜——
        // builtin 有分格 = 评估期写过分；组合有分格 = merged entry 格
        for (int row = 0; row < rowCount; row++) {
            for (String id : expanded) {
                if (!request.entryStrategies().contains(id)) {
                    continue;
                }
                boolean[] written = scoreWrittenById.get(id);
                if (written[row]) {
                    score[row] = scoreById.get(id)[row];
                    scoreWritten[row] = true;
                    break;
                }
            }
        }
        return attribution.isEmpty()
                ? SignalColumns.of(entryColumns, exitColumns, score)
                : new SignalColumns(entryColumns, exitColumns, score, attribution);
    }

    /**
     * 窗口绑定扩展值源（M142）：{@code extLookup} 缝缺省（null）= 恒缺 MISSING
     * （纯行情条件零行为变化）；有缝时逐列向 app 层取 (列, 标的, 窗口末根日期)
     * 截面值——空窗口哨兵 NaN（上游矩阵路径缺格 NaN 同语义）。
     */
    private static SignalConditionEvaluator.ExtValues extValues(StrategyBacktestRequest request,
                                                                StrategyWindow window) {
        StrategyBacktestRequest.ExtLookup lookup = request.extLookup();
        if (lookup == null || window.isEmpty()) {
            return SignalConditionEvaluator.ExtValues.MISSING;
        }
        LocalDate asOf = window.latest().date();
        return column -> lookup.value(column, window.symbol(), asOf);
    }

    private static void recordSignal(int row, StrategySignal signal, boolean[] entryColumn,
                                     boolean[] exitColumn, double[] score, boolean[] scoreWritten) {
        entryColumn[row] |= signal.hit();
        exitColumn[row] |= signal.exit();
        // 多策略同评：逐 id 捕获（面板 score 物化在合并后按 expanded 序首胜）；
        // 同一 id 单评单写，覆写不发生
        if (score != null && signal.score() != null) {
            score[row] = signal.score();
            scoreWritten[row] = true;
        }
    }

    private static Map<String, List<StrategyBar>> groupBars(List<Row> rows) {
        Map<String, List<StrategyBar>> bySymbol = new TreeMap<>();
        for (Row row : rows) {
            bySymbol.computeIfAbsent(row.symbol, k -> new ArrayList<>()).add(row.bar);
        }
        return bySymbol;
    }

    // ── 面板装配 ──────────────────────────────────────────────────────

    private static BacktestPanel assemblePanel(List<Row> rows, SignalColumns columns,
                                               boolean[] mergedEntry, boolean[] mergedExit,
                                               LimitLockFlags locks,
                                               PanelData data) {
        BacktestPanel.Builder builder = BacktestPanel.builder();
        boolean hfq = data.priceBasis() == PriceBasis.HFQ;
        builder.hfq(hfq);
        boolean[] upFlags = locks.limitUp();
        boolean[] downFlags = locks.limitDown();
        for (int i = 0; i < rows.size(); i++) {
            StrategyBar bar = rows.get(i).bar;
            builder.addRow(rows.get(i).symbol, bar.date(),
                    bar.open(), bar.high(), bar.low(), bar.close(), bar.volume(),
                    columns.score[i], rows.get(i).name,
                    upFlags[i], downFlags[i],
                    mergedEntry[i], mergedExit[i],
                    hfq ? scaleOf(data, rows.get(i).symbol, bar.date()) : 1.0);
        }
        // 信号命名列（矩阵 signal code 编码按注入顺序 first-true-wins）。
        // 组合列替换为逐子归因覆盖列（checkpoint §三十一；上游 composite.py
        // entry_signal_code=「首命中子索引」+ ids 表 composite:{child} 同语义——
        // child 序 first-true-wins = 每个合并命中格归因到首个命中子）
        for (Map.Entry<String, boolean[]> entry : columns.entry().entrySet()) {
            Map<String, boolean[]> overlays = columns.attribution().get(entry.getKey());
            if (overlays == null) {
                builder.entrySignalColumn(entry.getKey(), entry.getValue());
                continue;
            }
            for (Map.Entry<String, boolean[]> overlay : overlays.entrySet()) {
                builder.entrySignalColumn(overlay.getKey(), overlay.getValue());
            }
        }
        for (Map.Entry<String, boolean[]> entry : columns.exit().entrySet()) {
            builder.exitSignalColumn(entry.getKey(), entry.getValue());
        }
        // 参考列（build_market_matrix 固定请求 field_columns 的 ma 族；顺序即解析优先级）
        builder.referenceColumn("ma5", trendColumn(rows, StrategyBar::ma5));
        builder.referenceColumn("ma10", trendColumn(rows, StrategyBar::ma10));
        builder.referenceColumn("ma20", trendColumn(rows, StrategyBar::ma20));
        return builder.build();
    }

    /** hfq 的逐 (标的, 日) 累计因子；缺项 1.0（无事件标的——上游 by_symbol.get(·, 1.0) 同义）。 */
    private static double scaleOf(PanelData data, String symbol, LocalDate date) {
        Map<LocalDate, Double> byDate = data.scales().get(symbol);
        if (byDate == null) {
            return 1.0;
        }
        Double value = byDate.get(date);
        return value == null || !(value > 0) ? 1.0 : value;
    }

    private static double[] trendColumn(List<Row> rows, Function<StrategyBar, Double> getter) {
        double[] column = new double[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            Double value = getter.apply(rows.get(i).bar);
            column[i] = value == null ? Double.NaN : value;
        }
        return column;
    }

    private static List<String> rowSymbols(List<Row> rows) {
        return rows.stream().map(r -> r.symbol).toList();
    }

    private static List<LocalDate> rowDates(List<Row> rows) {
        return rows.stream().map(r -> r.bar.date()).toList();
    }

    private static List<String> rowNames(List<Row> rows) {
        return rows.stream().map(r -> r.name).toList();
    }

    private static int countTrue(boolean[] flags) {
        int count = 0;
        for (boolean flag : flags) {
            if (flag) {
                count++;
            }
        }
        return count;
    }
}
