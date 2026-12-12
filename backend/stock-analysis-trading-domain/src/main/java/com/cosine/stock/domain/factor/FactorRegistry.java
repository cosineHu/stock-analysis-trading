package com.cosine.stock.domain.factor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 因子注册表（票 M4-05，registry.py L-REG 单一权威源逐条移植，baseline e9359c4fa77e）。
 *
 * <p><b>77 内置 = 25 base + 52 virtual</b>；目录顺序 = TSP 历史 FACTOR_COLUMNS
 * 顺序（mining_schedule 取前 48 个），<b>不得重排</b>——顺序快照由
 * testfix {@code FactorRegistryGoldenTest} 以 registry-golden.json（真跑
 * registry.py 产物）逐项锁定。动态注册位（custom/composite，票 M4-06 用）：
 * 目录因子在前、动态因子按注册顺序追加；重复 id 且版本未提升拒绝
 * （fail-closed）；内置目录因子不可注销。
 *
 * <p><b>覆盖档位</b>（降级判定推导规则见 {@link FactorCoverage}）：64 全功能 +
 * 13 降级点亮（turnover 系 6——缺历史时点流通股本数据面；财务 PIT 7——缺
 * financials 同步链路）。降级因子注册表结构照移植、值恒 null、目录标注
 * 数据面未就绪（CONTEXT.md「降级点亮」：数据面到位即自动点亮，无需改代码）。
 */
public final class FactorRegistry {

    private final Map<String, FactorSpec> registry = new LinkedHashMap<>();
    private final Set<String> builtinIds = new LinkedHashSet<>();

    private FactorRegistry() {
        for (FactorSpec spec : catalog()) {
            put(spec);
            builtinIds.add(spec.id());
        }
    }

    public static FactorRegistry withBuiltinDefaults() {
        return new FactorRegistry();
    }

    // ------------------------------------------------------------------ 查询面

    /** 取因子（未知 → null）。读侧与 register/unregister 同锁——动态注册面下防脏读/CME。 */
    public synchronized FactorSpec get(String id) {
        return id == null ? null : registry.get(id);
    }

    /** 按目录顺序返回全部因子（assetType 过滤适用资产；stableOnly 过滤实验/废弃）。 */
    public synchronized List<FactorSpec> all(String assetType, boolean stableOnly) {
        List<FactorSpec> out = new ArrayList<>();
        for (FactorSpec spec : registry.values()) {
            if (assetType != null && !spec.assetTypes().contains(assetType)) {
                continue;
            }
            if (stableOnly && !FactorSpec.STABILITY_STABLE.equals(spec.stability())) {
                continue;
            }
            out.add(spec);
        }
        return List.copyOf(out);
    }

    /** 内置目录因子（顺序 = FACTOR_COLUMNS；动态注册因子不含）。 */
    public synchronized List<FactorSpec> builtins() {
        List<FactorSpec> out = new ArrayList<>();
        for (String id : builtinIds) {
            out.add(registry.get(id));
        }
        return List.copyOf(out);
    }

    public int size() {
        return registry.size();
    }

    // ---------------------------------------------------------- 依赖/物化支撑

    /**
     * 递归展开依赖到基准列（registry.py factor_dependencies 语义）：未知 id 原样
     * 保留；base（空依赖）解析为其自身 id。
     */
    public synchronized Set<String> dependenciesOf(String id) {
        Set<String> resolved = new LinkedHashSet<>();
        expand(id, resolved);
        return Set.copyOf(resolved);
    }

    private void expand(String id, Set<String> resolved) {
        FactorSpec spec = registry.get(id);
        if (spec == null) {
            resolved.add(id);
            return;
        }
        if (spec.dependencies().isEmpty()) {
            resolved.add(spec.id());
            return;
        }
        for (String dep : spec.dependencies()) {
            expand(dep, resolved);
        }
    }

    /**
     * 沿依赖链累计的预热根数（registry.py {@code factor_warmup_bars} 逐条移植）。
     *
     * <p><b>为何不是「取 max 声明值」</b>：{@link FactorSpec#warmupBars()} 是单因子
     * 自身声明的窗口，而派生因子的实际预热是<b>沿公式路径累加</b>——{@code ma20_bias}
     * 声明 1，但其输入 {@code ma20} 需要 20 根，故真实预热 20。上游 v0.3.35 起以
     * 本函数替换「各引用因子声明值取 max」的旧口径（旧式会把 {@code ma20_bias}
     * 报成 1 根，前端「预热 N 日」据此显示「无预热」）。
     *
     * <p>规则（与上游同构）：
     * <ul>
     *   <li>未知 id / 无依赖叶列 → 指标历史表（{@code ma20}=20 等），未登记 → 1；</li>
     *   <li>带 {@code inputWindows} 的自定义/复合定义 → {@code max(declaredWarmup,
     *       max(子输入预热 + 该输入额外需要的根数))}；</li>
     *   <li>复合（components）→ 成员预热取 max；</li>
     *   <li>普通派生（既有依赖声明）→ {@code warmupBars - 1 + max(子预热)}。</li>
     * </ul>
     * 并列输入取最大值；整体取全部因子的最大值（一次取多个 id 时为最坏预热）。
     */
    public synchronized int warmupBarsOf(Collection<String> factorIds) {
        Map<String, Integer> warmups = new LinkedHashMap<>();
        for (String fid : calculationOrder(factorIds)) {
            FactorSpec spec = registry.get(fid);
            if (spec == null) {
                warmups.put(fid, indicatorHistory(fid));
                continue;
            }
            Map<String, Integer> windows = spec.inputWindows();
            if (!windows.isEmpty()) {
                int best = spec.declaredWarmup();
                for (Map.Entry<String, Integer> e : windows.entrySet()) {
                    best = Math.max(best, warmups.getOrDefault(e.getKey(), 1) + e.getValue());
                }
                warmups.put(fid, best);
            } else if (spec.kind() == FactorSpec.Kind.COMPOSITE) {
                // 组合因子预热 = 成员预热取 max（上游 components 分支对偶；本仓
                // composite 的成员权重编码在 expression 而不在 spec，故按 kind 判别）。
                int best = 1;
                for (String member : spec.inputs()) {
                    best = Math.max(best, warmups.getOrDefault(member, 1));
                }
                warmups.put(fid, best);
            } else if (!spec.inputs().isEmpty()) {
                int best = 1;
                for (String dep : spec.inputs()) {
                    best = Math.max(best, warmups.getOrDefault(dep, 1));
                }
                warmups.put(fid, spec.warmupBars() - 1 + best);
            } else {
                warmups.put(fid, Math.max(spec.warmupBars(), indicatorHistory(fid)));
            }
        }
        int out = 1;
        for (int v : warmups.values()) {
            out = Math.max(out, v);
        }
        return out;
    }

    /** 单因子预热便捷重载。 */
    public synchronized int warmupBarsOf(String factorId) {
        return warmupBarsOf(List.of(factorId));
    }

    /**
     * 依赖拓扑序（registry.py {@code factor_calculation_order} 对偶）：保留 DSL
     * 引用的中间因子与组合成员，成环即抛（注册面已有无环闸，此处为二道防线）。
     */
    public synchronized List<String> calculationOrder(Collection<String> factorIds) {
        List<String> ordered = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>();
        Set<String> visiting = new LinkedHashSet<>();
        List<String> roots = new ArrayList<>(new TreeSet<>(factorIds));
        for (String root : roots) {
            visitOrder(root, visited, visiting, ordered);
        }
        return List.copyOf(ordered);
    }

    private void visitOrder(String id, Set<String> visited, Set<String> visiting, List<String> ordered) {
        if (visiting.contains(id)) {
            throw new IllegalArgumentException("factor 依赖环: " + id);
        }
        if (visited.contains(id)) {
            return;
        }
        visiting.add(id);
        FactorSpec spec = registry.get(id);
        if (spec != null) {
            for (String dep : new TreeSet<>(spec.inputs())) {
                visitOrder(dep, visited, visiting, ordered);
            }
        }
        visiting.remove(id);
        visited.add(id);
        ordered.add(id);
    }

    /**
     * 指标历史表（registry.py {@code _INDICATOR_HISTORY}）：形成该指标本身所需的
     * 根数。未登记列按 1（无滚动窗口）。
     */
    private static int indicatorHistory(String column) {
        return INDICATOR_HISTORY.getOrDefault(column, 1);
    }

    private static final Map<String, Integer> INDICATOR_HISTORY = buildIndicatorHistory();

    private static Map<String, Integer> buildIndicatorHistory() {
        Map<String, Integer> m = new HashMap<>();
        for (int n : new int[]{5, 10, 20, 30, 60}) {
            m.put("ma" + n, n);
            m.put("ema" + n, n);
            m.put("momentum_" + n + "d", n + 1);
        }
        for (int n : new int[]{6, 14, 24}) {
            m.put("rsi_" + n, n + 1);
        }
        m.put("vol_ma5", 5);
        m.put("vol_ma10", 10);
        m.put("vol_ratio_5d", 6);
        m.put("high_60d", 60);
        m.put("low_60d", 60);
        m.put("boll_upper", 20);
        m.put("boll_lower", 20);
        m.put("annual_vol_20d", 21);
        m.put("atr_14", 15);
        m.put("macd_dif", 26);
        m.put("macd_dea", 35);
        m.put("macd_hist", 35);
        m.put("kdj_k", 9);
        m.put("kdj_d", 9);
        m.put("kdj_j", 9);
        return Map.copyOf(m);
    }

    // ------------------------------------------------------------ 动态注册位

    /**
     * 注册因子；重复 id 且版本未提升时拒绝（fail-closed，registry.py 同语义）。
     * 动态因子更新须经 {@link FactorSpec#bumped()} 提升版本；内置目录因子同受
     * 版本门禁（unregister 对内置 fail-closed，覆盖仅限显式提升版本）。
     */
    public synchronized void register(FactorSpec spec) {
        // lang 契约 fail-closed（registry.py 消费点门禁对偶）：lang=python 的定义
        // 仅在携带可执行表达式时可注册——本仓未实现 Python 求值，动态注册绕过
        // toSpec 门禁的路径在此拦截
        if (FactorSpec.LANG_PYTHON.equals(spec.lang())) {
            throw new IllegalArgumentException(
                    "lang=python 因子本仓暂不支持 (T2 表达式级 Python 未移植), 仅接受 dsl: "
                            + spec.id());
        }
        FactorSpec existing = registry.get(spec.id());
        if (existing != null && existing.version() >= spec.version()) {
            throw new IllegalArgumentException("factor id 已注册且版本未提升: " + spec.id());
        }
        requireAcyclic(spec);
        put(spec);
    }

    /**
     * 依赖无环校验（审查 S4：成环后 dependenciesOf 无限递归 → StackOverflowError
     * 直穿 compile() fail-closed 契约——注册面拦下，错误在保存时暴露而非编译时爆炸）。
     */
    private void requireAcyclic(FactorSpec spec) {
        Set<String> path = new LinkedHashSet<>();
        visit(spec.id(), spec, path);
    }

    private void visit(String id, FactorSpec pending, Set<String> path) {
        if (!path.add(id)) {
            throw new IllegalArgumentException("factor 依赖环: " + id);
        }
        FactorSpec resolved = id.equals(pending.id()) ? pending : registry.get(id);
        if (resolved != null) {
            for (String dep : resolved.dependencies()) {
                visit(dep, pending, path);
            }
        }
        path.remove(id);
    }

    /**
     * 注销动态注册的因子；内置目录因子不可注销（fail-closed）。返回被注销的
     * spec（未命中 → null）。
     */
    public synchronized FactorSpec unregister(String id) {
        if (builtinIds.contains(id)) {
            throw new IllegalArgumentException("内置因子不可注销: " + id);
        }
        return registry.remove(id);
    }

    private void put(FactorSpec spec) {
        registry.put(spec.id(), spec);
    }

    // ------------------------------------------------------------- 77 内置目录

    /**
     * 内置目录（顺序即历史 FACTOR_COLUMNS 顺序，registry.py _CATALOG 逐条移植；
     * virtual 条目携带本仓 DSL 值表达式——语义以 TSP scoring_value_expr 为准，
     * 由 virtual-golden.json 逐值对拍锁定；ret_skew_20d / up_days_20d 的
     * null 传播语义无法以本 DSL 精确表达，expression 为 null 走原生计算器）。
     */
    private static List<FactorSpec> catalog() {
        List<FactorSpec> c = new ArrayList<>();
        // --- 动量 (base x6) ---
        c.add(FactorSpec.base("momentum_5d", "5日动量", "动量", "5个交易日累计收益率"));
        c.add(FactorSpec.base("momentum_10d", "10日动量", "动量", "10个交易日累计收益率"));
        c.add(FactorSpec.base("momentum_20d", "20日动量", "动量", "20个交易日累计收益率"));
        c.add(FactorSpec.base("momentum_30d", "30日动量", "动量", "30个交易日累计收益率"));
        c.add(FactorSpec.base("momentum_60d", "60日动量", "动量", "60个交易日累计收益率"));
        c.add(FactorSpec.base("change_pct", "日涨跌幅", "动量", "当日收盘相对前收盘的收益率"));
        // --- 均线偏离 (virtual x10) ---
        c.add(FactorSpec.virtual("ma5_bias", "MA5乖离", "均线偏离", "收盘价 / MA5 - 1",
                Set.of("close", "ma5"), "close / ma5 - 1"));
        c.add(FactorSpec.virtual("ma10_bias", "MA10乖离", "均线偏离", "收盘价 / MA10 - 1",
                Set.of("close", "ma10"), "close / ma10 - 1"));
        c.add(FactorSpec.virtual("ma20_bias", "MA20乖离", "均线偏离", "收盘价 / MA20 - 1",
                Set.of("close", "ma20"), "close / ma20 - 1"));
        c.add(FactorSpec.virtual("ma30_bias", "MA30乖离", "均线偏离", "收盘价 / MA30 - 1",
                Set.of("close", "ma30"), "close / ma30 - 1"));
        c.add(FactorSpec.virtual("ma60_bias", "MA60乖离", "均线偏离", "收盘价 / MA60 - 1",
                Set.of("close", "ma60"), "close / ma60 - 1"));
        c.add(FactorSpec.virtual("ema5_bias", "EMA5乖离", "均线偏离", "收盘价 / EMA5 - 1",
                Set.of("close", "ema5"), "close / ema5 - 1"));
        c.add(FactorSpec.virtual("ema10_bias", "EMA10乖离", "均线偏离", "收盘价 / EMA10 - 1",
                Set.of("close", "ema10"), "close / ema10 - 1"));
        c.add(FactorSpec.virtual("ema20_bias", "EMA20乖离", "均线偏离", "收盘价 / EMA20 - 1",
                Set.of("close", "ema20"), "close / ema20 - 1"));
        c.add(FactorSpec.virtual("ema30_bias", "EMA30乖离", "均线偏离", "收盘价 / EMA30 - 1",
                Set.of("close", "ema30"), "close / ema30 - 1"));
        c.add(FactorSpec.virtual("ema60_bias", "EMA60乖离", "均线偏离", "收盘价 / EMA60 - 1",
                Set.of("close", "ema60"), "close / ema60 - 1"));
        // --- 超买超卖 (base x3) ---
        c.add(FactorSpec.base("rsi_6", "RSI(6)", "超买超卖", "6日相对强弱指标"));
        c.add(FactorSpec.base("rsi_14", "RSI(14)", "超买超卖", "14日相对强弱指标"));
        c.add(FactorSpec.base("rsi_24", "RSI(24)", "超买超卖", "24日相对强弱指标"));
        // --- 趋势 (base x4 + virtual x4) ---
        c.add(FactorSpec.base("macd_hist", "MACD柱(原值)", "趋势",
                "兼容历史研究; 跨股票比较建议优先使用MACD柱强度").scaleFree(false));
        c.add(FactorSpec.virtual("macd_dif_pct", "MACD DIF强度", "趋势", "MACD DIF / 收盘价",
                Set.of("close", "macd_dif"), "macd_dif / close"));
        c.add(FactorSpec.virtual("macd_dea_pct", "MACD DEA强度", "趋势", "MACD DEA / 收盘价",
                Set.of("close", "macd_dea"), "macd_dea / close"));
        c.add(FactorSpec.virtual("macd_hist_pct", "MACD柱强度", "趋势",
                "MACD柱 / 收盘价, 消除股价尺度影响",
                Set.of("close", "macd_hist"), "macd_hist / close"));
        c.add(FactorSpec.base("kdj_k", "KDJ-K", "趋势", "KDJ指标K值"));
        c.add(FactorSpec.base("kdj_d", "KDJ-D", "趋势", "KDJ指标D值"));
        c.add(FactorSpec.base("kdj_j", "KDJ-J", "趋势", "KDJ指标J值"));
        c.add(FactorSpec.virtual("boll_position", "布林位置", "趋势",
                "收盘价在布林带下轨到上轨之间的位置",
                Set.of("close", "boll_upper", "boll_lower"),
                "(close - boll_lower) / (boll_upper - boll_lower)"));
        // --- 波动率 (base x3 + virtual x3) ---
        c.add(FactorSpec.base("annual_vol_20d", "20日波动率", "波动率", "20日收益率年化标准差"));
        c.add(FactorSpec.base("atr_14", "ATR(14)原值", "波动率",
                "兼容历史研究; 跨股票比较建议优先使用ATR相对波动").scaleFree(false));
        c.add(FactorSpec.virtual("atr_pct", "ATR相对波动", "波动率", "ATR(14) / 收盘价",
                Set.of("close", "atr_14"), "atr_14 / close"));
        c.add(FactorSpec.base("amplitude", "日振幅", "波动率", "当日高低价差 / 前收盘价"));
        c.add(FactorSpec.virtual("boll_width", "布林带宽", "波动率", "布林带上下轨宽度 / MA20",
                Set.of("ma20", "boll_upper", "boll_lower"),
                "(boll_upper - boll_lower) / ma20"));
        // --- 量价 (base x2 + virtual x7) ---
        c.add(FactorSpec.base("vol_ratio_5d", "5日量比", "量价", "当日成交量 / 前5日平均成交量"));
        c.add(FactorSpec.virtual("vol_ratio_10d", "10日量比", "量价",
                "当日成交量 / 前10日平均成交量", Set.of("volume"),
                "volume / ts_mean(ts_delay(volume, 1), 10)").withWarmup(11));
        c.add(FactorSpec.virtual("vol_trend_5_10", "成交量趋势", "量价",
                "5日平均成交量 / 10日平均成交量 - 1",
                Set.of("vol_ma5", "vol_ma10"), "vol_ma5 / vol_ma10 - 1"));
        c.add(FactorSpec.base("turnover_rate", "换手率", "量价",
                "使用历史时点流通股本计算的当日换手率"));
        c.add(FactorSpec.virtual("turnover_ratio_5d", "换手率放大", "量价",
                "当日换手率 / 前5日平均换手率 - 1", Set.of("turnover_rate"),
                "turnover_rate / ts_mean(ts_delay(turnover_rate, 1), 5) - 1").withWarmup(6));
        c.add(FactorSpec.virtual("log_amount", "成交额对数", "量价",
                "ln(成交额 + 1), 降低极端规模影响", Set.of("amount"),
                "log(amount + 1)").scaleFree(false));
        c.add(FactorSpec.virtual("amount_ratio_5d", "成交额放大", "量价",
                "当日成交额 / 前5日平均成交额 - 1", Set.of("amount"),
                "amount / ts_mean(ts_delay(amount, 1), 5) - 1").withWarmup(6));
        // --- 价格位置 (virtual x6) ---
        c.add(FactorSpec.virtual("gap_return", "开盘跳空", "价格位置", "开盘价 / 前收盘价 - 1",
                Set.of("open", "prev_close"), "open / prev_close - 1"));
        c.add(FactorSpec.virtual("intraday_return", "日内收益", "价格位置", "收盘价 / 开盘价 - 1",
                Set.of("open", "close"), "close / open - 1"));
        c.add(FactorSpec.virtual("close_position", "收盘位置", "价格位置",
                "收盘价在当日最低价到最高价之间的位置",
                Set.of("high", "low", "close"), "(close - low) / (high - low)"));
        c.add(FactorSpec.virtual("distance_to_high_60d", "距60日高点", "价格位置",
                "收盘价 / 60日最高收盘价 - 1", Set.of("close", "high_60d"),
                "close / high_60d - 1"));
        c.add(FactorSpec.virtual("distance_from_low_60d", "距60日低点", "价格位置",
                "收盘价 / 60日最低收盘价 - 1", Set.of("close", "low_60d"),
                "close / low_60d - 1"));
        // 估值族用未复权交易所收盘 raw_close（上游 beeb06245：前复权 close 在除权日
        // 会扭曲估值比——raw_close 与成交额/成交量同处交易所口径，比率才是真实估值）
        c.add(FactorSpec.virtual("vwap_bias", "VWAP乖离", "价格位置",
                "交易所收盘价 / 当日成交均价 - 1, 成交均价 = 成交额 / (成交量x100)",
                Set.of("raw_close", "volume", "amount"),
                "raw_close / (amount / (volume * 100)) - 1"));
        // --- 收益形态 (virtual x3, 滚动窗口) ---
        c.add(FactorSpec.virtual("max_ret_20d", "20日最大单日涨幅", "收益形态",
                "近20个交易日单日涨幅最大值(彩票效应, 高值代表博彩型特征强)",
                Set.of("close"),
                "ts_max(close / ts_delay(close, 1) - 1, 20)").withWarmup(21));
        c.add(FactorSpec.virtual("ret_skew_20d", "20日收益偏度", "收益形态",
                "近20个交易日日收益偏度, 高值代表右偏(偶发大涨)",
                Set.of("close"), null).withWarmup(21));
        c.add(FactorSpec.virtual("up_days_20d", "20日上涨天数", "收益形态",
                "近20个交易日中上涨天数(0~20)", Set.of("close"), null).withWarmup(21));
        // --- 流动性 (virtual x2) ---
        c.add(FactorSpec.virtual("amihud_20d", "20日Amihud非流动性", "流动性",
                "近20日平均 |日涨跌幅| / 成交额(亿元), 高值代表流动性差",
                Set.of("close", "amount"),
                "ts_mean(abs(close / ts_delay(close, 1) - 1) / (amount / 100000000), 20)")
                .withWarmup(21));
        c.add(FactorSpec.virtual("turnover_z_60d", "换手率60日z分", "流动性",
                "(当日换手率 - 前60日均值) / 前60日标准差, 衡量换手异动",
                Set.of("turnover_rate"),
                "(turnover_rate - ts_mean(ts_delay(turnover_rate, 1), 60)) "
                        + "/ ts_std(ts_delay(turnover_rate, 1), 60)").withWarmup(61));
        // --- 量价 (续, virtual x2) ---
        c.add(FactorSpec.virtual("vol_price_corr_20d", "20日量价相关", "量价",
                "近20个交易日日涨跌幅与成交量的相关系数, 高值代表量价同向",
                Set.of("close", "volume"),
                "ts_corr(close / ts_delay(close, 1) - 1, volume, 20)").withWarmup(21));
        c.add(FactorSpec.virtual("vol_trend_5_60", "量能趋势(5/60)", "量价",
                "5日平均成交量 / 60日平均成交量 - 1", Set.of("volume"),
                "ts_mean(volume, 5) / ts_mean(volume, 60) - 1").withWarmup(60));
        // --- 涨停基因 (virtual x2) ---
        c.add(FactorSpec.virtual("limit_up_count_20d", "涨停基因(20日)", "涨停基因",
                "近20个交易日涨停次数", Set.of("consecutive_limit_ups"),
                "ts_sum(if_else(consecutive_limit_ups > 0, 1, 0), 20)").withWarmup(21));
        c.add(FactorSpec.virtual("limit_up_count_60d", "涨停基因(60日)", "涨停基因",
                "近60个交易日涨停次数", Set.of("consecutive_limit_ups"),
                "ts_sum(if_else(consecutive_limit_ups > 0, 1, 0), 60)").withWarmup(61));
        // --- 财务 (点时, 仅股票, base x7) ---
        c.add(FactorSpec.financial("pb_latest", "市净率(最新公告)",
                "收盘价 / 最新已公告每股净资产; 无财务数据或公告前为空"));
        c.add(FactorSpec.financial("roe_latest", "ROE(最新公告)",
                "最新已公告净资产收益率(%); 无财务数据或公告前为空"));
        c.add(FactorSpec.financial("gross_margin_latest", "毛利率(最新公告)",
                "最新已公告销售毛利率(%)"));
        c.add(FactorSpec.financial("net_margin_latest", "净利率(最新公告)",
                "最新已公告销售净利率(%)"));
        c.add(FactorSpec.financial("revenue_yoy_latest", "营收增速(最新公告)",
                "最新已公告营业收入同比(%)"));
        c.add(FactorSpec.financial("net_income_yoy_latest", "净利增速(最新公告)",
                "最新已公告归母净利润同比(%)"));
        c.add(FactorSpec.financial("debt_ratio_latest", "资产负债率(最新公告)",
                "最新已公告资产负债率(%)"));
        // --- 扩充批次 (2026-09-05, virtual x16): 规模/收益分解/长窗口/下行风险/量能潮/换手水平 ---
        c.add(FactorSpec.virtual("log_float_mv", "流通市值对数", "规模",
                "ln(交易所收盘价 x 当日成交量 / 换手率), 由换手率反推流通股本, 高值代表大盘",
                Set.of("raw_close", "volume", "turnover_rate"),
                "log(raw_close * volume / turnover_rate)").scaleFree(false));
        c.add(FactorSpec.virtual("momentum_120d", "120日动量", "动量",
                "120个交易日累计收益率 (中期动量, 与短窗口互补)", Set.of("close"),
                "close / ts_delay(close, 120) - 1").withWarmup(121));
        c.add(FactorSpec.virtual("mom_accel_20_60", "动量加速度", "动量",
                "20日动量 - 60日动量, 衡量近期动量相对中期是否增强",
                Set.of("momentum_20d", "momentum_60d"),
                "momentum_20d - momentum_60d"));
        c.add(FactorSpec.virtual("rsi_14_delta_5d", "RSI五日变化", "超买超卖",
                "RSI(14) - 5日前的RSI(14), 衡量强弱指标的边际变化", Set.of("rsi_14"),
                "rsi_14 - ts_delay(rsi_14, 5)").withWarmup(6));
        c.add(FactorSpec.virtual("overnight_ret_20d", "20日隔夜收益", "收益形态",
                "近20日累计隔夜收益(开盘价/前收盘-1求和), A股隔夜与日内收益的定价机制不同",
                Set.of("open", "prev_close"),
                "ts_sum(open / prev_close - 1, 20)").withWarmup(21));
        c.add(FactorSpec.virtual("intraday_ret_20d", "20日日内收益", "收益形态",
                "近20日累计日内收益(收盘价/开盘价-1求和), 与隔夜收益构成收益分解",
                Set.of("open", "close"),
                "ts_sum(close / open - 1, 20)").withWarmup(21));
        c.add(FactorSpec.virtual("downside_vol_20d", "20日下行波动", "波动率",
                "sqrt(近20日 min(日收益,0)^2 均值), 只度量下跌侧风险" /* min(x,0) = x·(1−sign(x))/2 */, Set.of("close"),
                "sqrt(ts_mean(power((close / ts_delay(close, 1) - 1) * (1 - sign(close / ts_delay(close, 1) - 1)) / 2, 2), 20))")
                .withWarmup(21));
        c.add(FactorSpec.virtual("vol_regime_5_60", "波动率状态(5/60)", "波动率",
                "5日收益标准差 / 60日收益标准差, 高值代表波动骤然放大", Set.of("close"),
                "ts_std(close / ts_delay(close, 1) - 1, 5) "
                        + "/ ts_std(close / ts_delay(close, 1) - 1, 60)").withWarmup(61));
        c.add(FactorSpec.virtual("amplitude_trend_20_60", "振幅趋势(20/60)", "波动率",
                "20日平均振幅 / 60日平均振幅 - 1", Set.of("amplitude"),
                "ts_mean(amplitude, 20) / ts_mean(amplitude, 60) - 1").withWarmup(61));
        c.add(FactorSpec.virtual("obv_trend_20d", "20日量能潮", "量价",
                "近20日 sign(日收益)x成交量 之和 / (20日均量x20), 有界[-1,1], 净买入方向的一致性",
                Set.of("close", "volume"),
                "ts_sum(sign(close / ts_delay(close, 1) - 1) * volume, 20) "
                        + "/ (ts_mean(volume, 20) * 20)").withWarmup(21));
        c.add(FactorSpec.virtual("amount_mean_20d", "20日均成交额(亿)", "量价",
                "近20日平均成交额(亿元), 规模/流动性水平量", Set.of("amount"),
                "ts_mean(amount / 100000000, 20)").withWarmup(21).scaleFree(false));
        c.add(FactorSpec.virtual("turnover_mean_20d", "20日均换手", "流动性",
                "近20日平均换手率, A股经典低换手溢价因子", Set.of("turnover_rate"),
                "ts_mean(turnover_rate, 20)").withWarmup(21));
        c.add(FactorSpec.virtual("turnover_std_20d", "20日换手波动", "流动性",
                "近20日换手率标准差 / 均值 (变异系数), 衡量交易活跃的稳定性",
                Set.of("turnover_rate"),
                "ts_std(turnover_rate, 20) / ts_mean(turnover_rate, 20)").withWarmup(21));
        c.add(FactorSpec.virtual("position_240d", "一年价格位置", "价格位置",
                "收盘价在近240个交易日最低价到最高价之间的位置 (0~1)", Set.of("close"),
                "(close - ts_min(close, 240)) / (ts_max(close, 240) - ts_min(close, 240))")
                .withWarmup(241));
        c.add(FactorSpec.virtual("distance_to_high_240d", "距一年高点", "价格位置",
                "收盘价 / 240日最高收盘价 - 1, 接近0代表贴近一年新高", Set.of("close"),
                "close / ts_max(close, 240) - 1").withWarmup(241));
        c.add(FactorSpec.virtual("kdj_kd_diff", "KDJ K-D差", "趋势",
                "KDJ K值 - D值, 正值代表快线在慢线上方", Set.of("kdj_k", "kdj_d"),
                "kdj_k - kdj_d"));
        return List.copyOf(c);
    }
}
