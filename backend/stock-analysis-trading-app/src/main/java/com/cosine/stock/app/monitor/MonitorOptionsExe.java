package com.cosine.stock.app.monitor;

import com.cosine.stock.domain.monitor.MonitorRuleFields;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * GET /api/monitor-rules/options 用例（票 M3-03）——前端表单选项集，
 * 形状对齐 vendored api.ts L961-978 MonitorRuleOptions（port-trace 同票登记）。
 *
 * <p><b>最小真实集</b>原则（未接线项空集/null 不臆造）：
 * <ul>
 *   <li>{@code threshold_fields} = {@link MonitorRuleFields} 白名单（本仓 M2 指标
 *       真实面，与校验白名单同源——options 能选出的字段 POST 必然接受）；</li>
 *   <li>{@code builtin_signals} = 空集——本仓未物化 signal_* 布尔列（TSP 来自
 *       enriched 面板信号列 + 分时信号；引用仍可存，走 runtime_warning 声明）；</li>
 *   <li>{@code custom_signals} = 空集——csg_ 自定义信号属 M5/M6 域（spec Out of
 *       Scope A9）；键保留（vendored 接口要求形状完整），值如实为空；</li>
 *   <li>{@code intraday_signal_support} = 不可用声明（TSP intraday_monitor_support
 *       同形状）：本地分钟 K 数据面未接入 → available=false / source=null /
 *       max_symbols=0 / reason 固定文案；</li>
 *   <li>{@code sector_targets} = {index:[],concept:[],industry:[]}——THS 板块
 *       目录数据面未接入（spec Out of Scope）；</li>
 *   <li>{@code types} = 8 项（TSP 同表<b>不含 ladder</b>——TSP 的封单规则由天梯页
 *       托管创建；模型层仍接受 9 种 type，options 仅镜像表单选项集）；</li>
 *   <li>{@code directions} = 3 项（entry/exit/both，TSP 同表；up/down 为
 *       ladder/sector/abnormal 专用位，由各类型编辑面固定注入，不在全局选项）。</li>
 * </ul>
 */
@Component
public class MonitorOptionsExe {

    /** 分时信号支持声明（TSP intraday_monitor_support 不可用分支同形状）。 */
    private static final Map<String, Object> INTRADAY_UNSUPPORTED = buildIntradayUnsupported();

    /** 枚举选项 {key,label}（TSP options 同表文案）。 */
    private static List<Map<String, Object>> options(String[][] pairs) {
        List<Map<String, Object>> out = new ArrayList<>(pairs.length);
        for (String[] pair : pairs) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("key", pair[0]);
            entry.put("label", pair[1]);
            out.add(entry);
        }
        return List.copyOf(out);
    }

    /**
     * options 出参（MonitorRuleOptions 全形状，键序对齐 api.ts 接口声明序）。
     *
     * <p><b>M5/M6 前置标注（C 组 #8 复核在案）</b>：上游 builtin/custom signals
     * 分支已删除，自定义信号选项键名口径为
     * {@code intraday_column_name(cs.id) if timeframe=="intraday" else resolve_column(cs)}
     * （csg_/csgi_ 前缀规则）；本仓信号选项空集（键保留）当前输出不受影响，
     * 接线自定义信号时<b>必须</b>对齐该键名口径，避免监控条件列名与 enriched
     * 运行时列失配。
     */
    public Map<String, Object> options() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("threshold_fields", MonitorRuleFields.labeledThresholdFields());
        out.put("builtin_signals", List.of());
        out.put("custom_signals", List.of());
        out.put("operators", List.of(">", ">=", "<", "<=", "==", "!="));
        out.put("types", options(new String[][]{
                {"signal", "信号"},
                {"price", "价格/涨跌"},
                {"market", "市场异动"},
                {"strategy", "策略监控"},
                {"abnormal", "异动监控"},
                {"sector", "板块监控"},
                {"volume_delta", "轮询放量"},
                {"date", "日期提醒"},
        }));
        out.put("scopes", options(new String[][]{
                {"symbols", "指定标的"},
                {"watchlist_group", "自选分组"},
                {"all", "全市场"},
                {"sector", "板块"},
        }));
        out.put("logics", options(new String[][]{
                {"and", "全部满足 (AND)"},
                {"or", "任一满足 (OR)"},
        }));
        out.put("severities", options(new String[][]{
                {"info", "普通"},
                {"warn", "警告"},
                {"critical", "重要"},
        }));
        out.put("directions", options(new String[][]{
                {"entry", "入场"},
                {"exit", "出场"},
                {"both", "出入都报"},
        }));
        out.put("intraday_signal_support", INTRADAY_UNSUPPORTED);
        Map<String, Object> sectorTargets = new LinkedHashMap<>();
        sectorTargets.put("index", List.of());
        sectorTargets.put("concept", List.of());
        sectorTargets.put("industry", List.of());
        out.put("sector_targets", sectorTargets);
        return out;
    }

    private static Map<String, Object> buildIntradayUnsupported() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", false);
        m.put("source", null);
        m.put("max_symbols", 0);
        m.put("reason", "本地分钟K数据面未接入");
        return m;
    }
}
