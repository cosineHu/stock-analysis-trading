package com.cosine.stock.app.ai.analyze;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 关注重点指令（票01；上游 ai_provider.py build_focus_instruction +
 * _FOCUS_BLOCKLIST 逐字移植）：有关注点时要求模型在报告结构前先回应；
 * 涉交易建议的表达保留语义但要求转中立分析（不整段丢弃）。
 */
public final class AiFocusBuilder {

    /** 上游 _FOCUS_BLOCKLIST（:93-101）逐字。 */
    private static final Pattern FOCUS_BLOCKLIST = Pattern.compile(
            "买入|卖出|加仓|减仓|轻仓|重仓|半仓|全仓|仓位|止损|止盈|"
                    + "操作建议|买卖点|买卖区间|建仓|平仓|清仓|调仓|"
                    + "追高|低吸|反包|抄底|逃顶|进攻|防守|"
                    + "激进|稳健|保守|目标价|能涨|会跌|预测涨|预测跌|"
                    + "荐股|推荐买|推荐卖|值得投资|现在买|可以买|能买|要不要买|买吗|卖吗|"
                    + "明日基调|交易计划|下单",
            Pattern.CASE_INSENSITIVE);

    private AiFocusBuilder() {
    }

    /** 上游 sanitize_focus（:104-109）：折叠空白。 */
    public static String sanitize(String focus) {
        return focus == null ? "" : focus.replaceAll("\\s+", " ").trim();
    }

    /** 空 → ""（调用方不追加段落）。 */
    public static String build(String focus, String reportName) {
        String text = sanitize(focus);
        if (text.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        lines.add("## 用户关注重点(必须优先回应)");
        lines.add("用户关注: " + text);
        lines.add("请在完整" + reportName + "最前面先输出 `### 0. 🔎 关注重点回应`,"
                + "用 2-4 条带具体数据的结论直接回应;随后继续完成既定报告结构,"
                + "并在相关章节加深分析。不要只复述问题。");
        if (FOCUS_BLOCKLIST.matcher(text).find()) {
            lines.add("该关注点含有买卖、仓位、目标价或预测类表达。不得给出相应操作结论;"
                    + "请将其转换为客观的技术/财务状态、关键价位、风险因素和条件情景后回应。");
        }
        return String.join("\n", lines);
    }
}
