package com.cosine.stock.app.screener;

import com.cosine.stock.domain.strategy.StrategyBar;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * screener 数值列解析（票 M2-07）：/run 条件 DSL、order_by、ext_columns 与
 * 命中行透出共用的<b>唯一</b>字段表（{@link StrategyBar} → double，NaN = 不可用，
 * fail-closed：NaN 参与任何比较恒为 false，与 TSP numpy NaN 口径一致）。
 * 列名即 TSP enriched/指标列 snake_case（thscode 为 canonical 形态，非数值列
 * 不入本表）。票 M4-04 追加派生族 16 列（momentum/ema/annual_vol/amplitude/
 * prev_close/vol_ma10/high_60d/low_60d）——既有 32 bar 列定义序不变、新列追加
 * （行形状向后兼容）。
 */
public final class ScreenerFields {

    /** TSP 引擎 DEFAULT_BASIC_FILTER 共同核心（票07 初筛镜像，见 ScreenerStage1Exe）。 */
    public static final double PRICE_MIN = 3.0;
    public static final double PRICE_MAX = 300.0;
    public static final double AMOUNT_MIN = 0.2e8;
    /** M132：TSP {@code DEFAULT_BASIC_FILTER.market_cap_min}（总市值，元）。 */
    public static final double MARKET_CAP_MIN = 10e8;
    /** M132：TSP {@code DEFAULT_BASIC_FILTER.exclude_new_days}（上市日至今的日历日下限）。 */
    public static final int EXCLUDE_NEW_DAYS = 30;

    /**
     * 估值维度列（票 M2-08）：非 bar 列，由 ScreenerRunExe 经估值缓存解析
     * （{@code *_pct} = 当日值在本地观测历史的百分位，观测不足为 null）。
     */
    public static final List<String> VALUATION_COLUMNS = List.of(
            "pe_ttm", "pe_mrq", "pb_mrq", "ps_ttm", "pcf_ttm", "pe_ttm_pct", "pb_mrq_pct");

    private static final Map<String, Function<StrategyBar, Double>> COLUMNS = build();

    private ScreenerFields() {
    }

    /** 全部支持列（bar 列 + 估值维度列，snake_case，定义序；DSL/order_by 校验入口）。 */
    public static List<String> supported() {
        List<String> all = new ArrayList<>(COLUMNS.keySet());
        all.addAll(VALUATION_COLUMNS);
        return List.copyOf(all);
    }

    /** bar 数值列（不含估值维度列——行透出分两段，估值列由 RunExe 装饰）。 */
    public static List<String> barColumns() {
        return List.copyOf(COLUMNS.keySet());
    }

    public static boolean supported(String column) {
        return column != null
                && (COLUMNS.containsKey(column) || VALUATION_COLUMNS.contains(column));
    }

    /**
     * 取数：未知列抛 {@link IllegalArgumentException}（fail-closed，调用方转
     * 400）；取值不可用（null）→ NaN。
     */
    public static double value(StrategyBar bar, String column) {
        Function<StrategyBar, Double> getter = COLUMNS.get(column);
        if (getter == null) {
            throw new IllegalArgumentException("unknown screener column: " + column);
        }
        Double v = getter.apply(bar);
        return v == null ? Double.NaN : v;
    }

    private static Map<String, Function<StrategyBar, Double>> build() {
        Map<String, Function<StrategyBar, Double>> m = new LinkedHashMap<>();
        m.put("open", StrategyBar::open);
        m.put("high", StrategyBar::high);
        m.put("low", StrategyBar::low);
        m.put("close", StrategyBar::close);
        m.put("volume", StrategyBar::volume);
        m.put("amount", StrategyBar::amount);
        m.put("raw_close", bar -> bar.enriched().rawClose());
        m.put("raw_high", bar -> bar.enriched().rawHigh());
        m.put("raw_low", bar -> bar.enriched().rawLow());
        m.put("turnover_rate", StrategyBar::turnoverRate);
        m.put("consecutive_limit_ups", bar -> (double) bar.consecutiveLimitUps());
        m.put("consecutive_limit_downs", bar -> (double) bar.consecutiveLimitDowns());
        m.put("change_pct", StrategyBar::changePct);
        m.put("ma5", StrategyBar::ma5);
        m.put("ma10", StrategyBar::ma10);
        m.put("ma20", StrategyBar::ma20);
        m.put("ma30", StrategyBar::ma30);
        m.put("ma60", StrategyBar::ma60);
        m.put("vol_ma5", StrategyBar::volMa5);
        m.put("vol_ratio_5d", StrategyBar::volRatio5d);
        m.put("macd_dif", StrategyBar::macdDif);
        m.put("macd_dea", StrategyBar::macdDea);
        m.put("macd_hist", StrategyBar::macdHist);
        m.put("rsi_6", StrategyBar::rsi6);
        m.put("rsi_14", StrategyBar::rsi14);
        m.put("rsi_24", StrategyBar::rsi24);
        m.put("boll_upper", StrategyBar::bollUpper);
        m.put("boll_lower", StrategyBar::bollLower);
        m.put("kdj_k", StrategyBar::kdjK);
        m.put("kdj_d", StrategyBar::kdjD);
        m.put("kdj_j", StrategyBar::kdjJ);
        m.put("atr_14", StrategyBar::atr14);
        // ---- 派生族 16 列（票 M4-04：追加于既有列序之后，行形状向后兼容）----
        // 列名 = TSP enriched/指标列 snake_case（momentum_5d/…/ema5/…/
        // annual_vol_20d/amplitude/prev_close/vol_ma10/high_60d/low_60d）。
        m.put("momentum_5d", StrategyBar::momentum5d);
        m.put("momentum_10d", StrategyBar::momentum10d);
        m.put("momentum_20d", StrategyBar::momentum20d);
        m.put("momentum_30d", StrategyBar::momentum30d);
        m.put("momentum_60d", StrategyBar::momentum60d);
        m.put("ema5", StrategyBar::ema5);
        m.put("ema10", StrategyBar::ema10);
        m.put("ema20", StrategyBar::ema20);
        m.put("ema30", StrategyBar::ema30);
        m.put("ema60", StrategyBar::ema60);
        m.put("annual_vol_20d", StrategyBar::annualVol20d);
        m.put("amplitude", StrategyBar::amplitude);
        m.put("prev_close", StrategyBar::prevClose);
        m.put("vol_ma10", StrategyBar::volMa10);
        m.put("high_60d", StrategyBar::high60d);
        m.put("low_60d", StrategyBar::low60d);
        return m;
    }

    /** 条件比较符。 */
    enum Op {
        GT, GE, LT, LE, EQ, NE;

        static Op parse(String raw) {
            return switch (raw) {
                case ">", "gt" -> GT;
                case ">=", "ge" -> GE;
                case "<", "lt" -> LT;
                case "<=", "le" -> LE;
                case "==", "=", "eq" -> EQ;
                case "!=", "<>", "ne" -> NE;
                default -> throw new IllegalArgumentException("unsupported operator: " + raw);
            };
        }

        boolean test(double left, double right) {
            return switch (this) {
                case GT -> left > right;
                case GE -> left >= right;
                case LT -> left < right;
                case LE -> left <= right;
                case EQ -> left == right;
                case NE -> left != right;
            };
        }
    }

    /** 单条已解析条件（「字段 + 比较符 + 阈值」最小 DSL，见 ScreenerRunExe javadoc）。 */
    record Condition(String column, Op op, double threshold) {

        static Condition parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("empty condition");
            }
            String text = raw.trim();
            // 无空格形态（"close>5"）与有空格形态（"close > 5"）统一：在比较符两侧插空格
            text = text.replaceAll("(>=|<=|==|!=|<>|>|<|=)", " $1 ").trim();
            String[] parts = text.split("\\s+");
            if (parts.length != 3) {
                throw new IllegalArgumentException(
                        "condition must be 'field op value': " + raw);
            }
            String column = parts[0].toLowerCase(Locale.ROOT);
            // M140：ext_ 扩展列形状在 parse 放行（存在性由运行链 ExtColumns.resolve
            // 反查裁决，未知列 SCREENER-008 loud）——白名单静态表不认识动态扩展列，
            // 形状门在此、语义门在运行链，两层职责不混
            if (!supported(column) && !column.startsWith("ext_")) {
                throw new IllegalArgumentException("unknown screener column: " + parts[0]);
            }
            Op op = Op.parse(parts[1]);
            double threshold;
            try {
                threshold = Double.parseDouble(parts[2]);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("condition threshold must be numeric: " + raw, e);
            }
            if (!Double.isFinite(threshold)) {
                throw new IllegalArgumentException("condition threshold must be finite: " + raw);
            }
            return new Condition(column, op, threshold);
        }

        boolean test(StrategyBar bar) {
            double v = ScreenerFields.value(bar, column());
            return test(v);
        }

        /** 估值列等外部取值路径：NaN = 不可用，fail-closed（与 bar 路径同语义）。 */
        boolean test(double v) {
            return Double.isFinite(v) && op().test(v, threshold());
        }
    }
}
