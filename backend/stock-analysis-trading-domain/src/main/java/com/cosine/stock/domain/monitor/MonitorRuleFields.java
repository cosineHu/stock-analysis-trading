package com.cosine.stock.domain.monitor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 监控规则条件字段表（票 M3-03）——阈值条件字段白名单 + 布尔信号列判定。
 *
 * <p><b>最小真实集</b>：阈值字段 = 本仓 M2 指标面真实可算列
 * （与 app 层 ScreenerFields.barColumns() 同源同序：前复权 OHLC/量额/原始价/
 * 换手/连板计数/涨跌幅 + MA/MACD/BOLL/KDJ/ATR/RSI 族；估值维度列与
 * deviate_*、momentum_*、ema_*、high_60d 等运行时派生列不在本仓 enriched 存储面，
 * 不进白名单——fail-closed：引用即 400，不静默存一条永不触发/永不满足的规则）。
 * 票 M3-06 追加市场级指标列（{@code market_*} 前缀 8 列 = M2-05 市场指标产物
 * 四件映射；仅 type=market 规则行产出，个股行缺列 NaN 恒 false）。
 * 标签取 TSP pipeline.ENRICHED_COLUMNS 中文文案（port-trace 同票登记）。
 *
 * <p>布尔信号列（op=truth 的 field）沿用 TSP 前缀约定：signal_（内置）/
 * csg_（自定义信号，M5/M6 域）。本仓未物化 signal_* 布尔列 → 引用合法但规则
 * 回带 runtime_warning（{@link MonitorRules#runtimeWarning}），不拒收。
 */
public final class MonitorRuleFields {

    /** 阈值条件字段 → 中文标签（定义序 = ScreenerFields.barColumns() 序）。 */
    private static final Map<String, String> THRESHOLD_FIELD_LABELS = build();

    /** 布尔信号列前缀（TSP _SIGNAL_PREFIXES）。 */
    private static final String[] SIGNAL_PREFIXES = {"signal_", "csg_"};

    /** 分时穿越信号字段（TSP intraday_signals.INTRADAY_SIGNAL_FIELDS）：仅 scope=symbols 可用。 */
    public static final Set<String> INTRADAY_SIGNAL_FIELDS = Set.of(
            "signal_intraday_avg_cross_up", "signal_intraday_avg_cross_down",
            "signal_intraday_zero_cross_up", "signal_intraday_zero_cross_down");

    public static boolean isThresholdField(String field) {
        return field != null && THRESHOLD_FIELD_LABELS.containsKey(field);
    }

    /** op=truth 条件的 field 是否为布尔信号列（signal_/csg_ 前缀）。 */
    public static boolean isSignalField(String field) {
        if (field == null) {
            return false;
        }
        for (String prefix : SIGNAL_PREFIXES) {
            if (field.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** options.threshold_fields 出参（{key,label} 列表，定义序）。 */
    public static List<Map<String, Object>> labeledThresholdFields() {
        List<Map<String, Object>> out = new ArrayList<>(THRESHOLD_FIELD_LABELS.size());
        THRESHOLD_FIELD_LABELS.forEach((key, label) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("key", key);
            entry.put("label", label);
            out.add(entry);
        });
        return List.copyOf(out);
    }

    public static Set<String> thresholdFieldKeys() {
        return Collections.unmodifiableSet(THRESHOLD_FIELD_LABELS.keySet());
    }

    /** 字段中文标签（告警 message 条件摘要用，票 M3-05）；未知字段原样返回。 */
    public static String labelOf(String field) {
        String label = field == null ? null : THRESHOLD_FIELD_LABELS.get(field);
        return label != null ? label : String.valueOf(field);
    }

    private static Map<String, String> build() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("open", "前复权开盘价");
        m.put("high", "前复权最高价");
        m.put("low", "前复权最低价");
        m.put("close", "前复权收盘价");
        m.put("volume", "成交量");
        m.put("amount", "成交额");
        m.put("raw_close", "原始收盘价(未复权)");
        m.put("raw_high", "原始最高价(未复权)");
        m.put("raw_low", "原始最低价(未复权)");
        m.put("turnover_rate", "换手率");
        m.put("consecutive_limit_ups", "连板数");
        m.put("consecutive_limit_downs", "连跌数");
        m.put("change_pct", "日涨跌幅(小数)");
        m.put("ma5", "5日简单均线");
        m.put("ma10", "10日简单均线");
        m.put("ma20", "20日简单均线");
        m.put("ma30", "30日简单均线");
        m.put("ma60", "60日简单均线(季线)");
        m.put("vol_ma5", "5日成交均量");
        m.put("vol_ratio_5d", "量比 (成交量/5日均量)");
        m.put("macd_dif", "MACD DIF线(快线-慢线)");
        m.put("macd_dea", "MACD DEA线(信号线)");
        m.put("macd_hist", "MACD柱状图 (DIF-DEA)×2");
        m.put("boll_upper", "布林带上轨 MA20+2σ");
        m.put("boll_lower", "布林带下轨 MA20-2σ");
        m.put("kdj_k", "KDJ K值");
        m.put("kdj_d", "KDJ D值");
        m.put("kdj_j", "KDJ J值 (3K-2D)");
        m.put("atr_14", "14日平均真实波幅");
        m.put("rsi_6", "6日相对强弱指标");
        m.put("rsi_14", "14日相对强弱指标");
        m.put("rsi_24", "24日相对强弱指标");
        // 市场级指标列（票 M3-06 扩白名单）：M2-05 市场指标产物真实面
        // （market_indicators Parquet，MarketIndicators 四件映射）。
        // 仅 type=market 规则行可产出（引擎装配市场行）；个股规则行缺列 → NaN 恒 false。
        m.put("market_temperature", "市场温度计(0-100)");
        m.put("market_breadth_above_ma5_ratio", "站稳MA5占比(0-1)");
        m.put("market_breadth_above_ma20_ratio", "站稳MA20占比(0-1)");
        m.put("market_breadth_above_ma60_ratio", "站稳MA60占比(0-1)");
        m.put("market_advance_ratio", "上涨参与度(0-1)");
        m.put("market_concentration_top10_gain", "涨幅头部10家集中度(0-1)");
        m.put("market_concentration_top10_amount", "成交额头部10家集中度(0-1)");
        m.put("market_active_index", "活跃市值指数");
        return Collections.unmodifiableMap(m);
    }

    private MonitorRuleFields() {
    }
}
