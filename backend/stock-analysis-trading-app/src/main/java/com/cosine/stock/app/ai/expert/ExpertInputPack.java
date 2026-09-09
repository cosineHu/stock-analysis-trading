package com.cosine.stock.app.ai.expert;

import java.util.List;

/**
 * 四专家用户数据段组装器（票 M5-02 ④输入包面）：纯函数、零 gateway 依赖——
 * 输入全部为字符串/简单 DTO 参数，数据获取在票 04 调度接线时由调用方完成。
 *
 * <p><b>移植语义</b>（DSA 资产移植 · ADR-0008，来源登记见 {@link ExpertPromptAssets} 类注释）：
 * <ul>
 *   <li>{@code git show dsa/main:src/analysis_context_pack_prompt.py}——数据块状态如实标注
 *       （「（缺失）」占位不补零）、数据限制规则（缺失只限制对应分析维度、缺失≠利好利空、
 *       只用给定数据不复述原始载荷）；</li>
 *   <li>{@code git show dsa/main:templates/_macros.j2}——行情快照字段口径
 *       （收/开/高/低/涨跌幅/换手/量）。</li>
 * </ul>
 *
 * <p>每段输出固定结构「任务头 → 数据段 → 数据限制 → 任务说明」：视角指令与输出要求
 * 在各专家 sysPrompt（{@link ExpertPromptAssets}），用户消息只承载当日数据。
 * NaN/Infinity/null 一律渲染为「（缺失）」占位，不补零、不编造。
 */
public final class ExpertInputPack {

    /** 「（缺失）」占位：null/NaN/空白统一渲染，不补零（DSA 缺失如实标注语义）。 */
    public static final String MISSING = "（缺失）";

    private ExpertInputPack() {
    }

    /** 行情快照简单 DTO（字段口径对齐 DSA _macros.j2 market_snapshot；Double 可为 null/NaN）。 */
    public record QuoteSnapshot(Double open, Double high, Double low, Double close,
                                Double pctChange, Double turnoverRate) {
    }

    /** 单个交易日 enriched 摘要行 DTO（technical 数据段用，取末 5 日）。 */
    public record DailyBar(String tradeDate, Double close, Double pctChange, Double turnoverRate) {
    }

    /** technical 数据段：行情快照 + 近 5 个交易日 enriched 摘要行。 */
    public static String technical(String stockCode, String stockName, String tradeDate,
                                   QuoteSnapshot quote, List<DailyBar> recentFiveDays) {
        StringBuilder sb = open("technical", "行情技术面", stockCode, stockName, tradeDate);
        sb.append("### 行情快照（当日）\n");
        if (quote == null) {
            sb.append("- ").append(MISSING).append('\n');
        } else {
            sb.append("- 开盘：").append(fmt(quote.open()))
                    .append(" | 最高：").append(fmt(quote.high()))
                    .append(" | 最低：").append(fmt(quote.low()))
                    .append(" | 收盘：").append(fmt(quote.close())).append('\n');
            sb.append("- 涨跌幅：").append(fmtPct(quote.pctChange()))
                    .append(" | 换手率：").append(fmtPct(quote.turnoverRate())).append('\n');
        }
        sb.append("### 近 5 个交易日（enriched 摘要行）\n");
        if (recentFiveDays == null || recentFiveDays.isEmpty()) {
            sb.append("- ").append(MISSING).append('\n');
        } else {
            for (DailyBar bar : recentFiveDays) {
                sb.append("- ").append(safe(bar == null ? null : bar.tradeDate()))
                        .append(" 收盘 ").append(fmt(bar == null ? null : bar.close()))
                        .append(" | 涨跌幅 ").append(fmtPct(bar == null ? null : bar.pctChange()))
                        .append(" | 换手率 ").append(fmtPct(bar == null ? null : bar.turnoverRate()))
                        .append('\n');
            }
        }
        return close(sb);
    }

    /** intel 数据段：fuyao 情报文本直接透传（不加工、不截断，保全证据链）。 */
    public static String intel(String stockCode, String stockName, String tradeDate, String fuyaoIntelText) {
        StringBuilder sb = open("intel", "新闻舆情情报", stockCode, stockName, tradeDate);
        sb.append("### 情报包文本（透传）\n");
        sb.append(fuyaoIntelText == null || fuyaoIntelText.isBlank() ? MISSING : fuyaoIntelText.trim());
        sb.append('\n');
        return close(sb);
    }

    /** risk 数据段：M3 异动当日触发清单（每条一行，空清单如实标注无触发记录）。 */
    public static String risk(String stockCode, String stockName, String tradeDate, List<String> anomalyTriggers) {
        StringBuilder sb = open("risk", "风险与异常筛查", stockCode, stockName, tradeDate);
        sb.append("### 当日异动触发清单\n");
        if (anomalyTriggers == null || anomalyTriggers.isEmpty()) {
            sb.append("- ").append(MISSING).append("（当日无触发记录）\n");
        } else {
            for (String trigger : anomalyTriggers) {
                sb.append("- ").append(safe(trigger)).append('\n');
            }
        }
        return close(sb);
    }

    /**
     * specialist 数据段：当日 builtin 策略触发信号清单（票 03/04 接通 screener 数据面的
     * 留接口——本轮签名即稳定面：接受 {@code List<String>}，空清单 = 当日无策略触发）。
     */
    public static String specialist(String stockCode, String stockName, String tradeDate, List<String> strategySignals) {
        StringBuilder sb = open("specialist", "策略信号解读", stockCode, stockName, tradeDate);
        sb.append("### 当日 builtin 策略触发信号清单\n");
        if (strategySignals == null || strategySignals.isEmpty()) {
            sb.append("- ").append(MISSING).append("（当日无策略触发信号）\n");
        } else {
            for (String signal : strategySignals) {
                sb.append("- ").append(safe(signal)).append('\n');
            }
        }
        return close(sb);
    }

    /** 任务头（DSA context pack 标的行语义：代码（名称）/交易日/档位缺失也如实标注）。 */
    private static StringBuilder open(String expertId, String task, String stockCode, String stockName, String tradeDate) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(task).append("任务\n");
        sb.append("- 标的：").append(safe(stockCode));
        if (stockName != null && !stockName.isBlank()) {
            sb.append("（").append(stockName.trim()).append("）");
        }
        sb.append('\n');
        sb.append("- 交易日：").append(safe(tradeDate)).append('\n');
        sb.append("- 数据面接口：").append(expertId).append("（本段只含给定数据，缺失处以「")
                .append(MISSING).append("」标注）\n");
        return sb;
    }

    /** 数据限制规则（DSA analysis_context_pack 数据限制节移植，四段共用）。 */
    private static String close(StringBuilder sb) {
        sb.append("## 数据限制\n");
        sb.append("- 标注「").append(MISSING).append("」的数据不补零、不编造：缺失只限制对应维度的结论，")
                .append("不得把缺失本身解读为利好或利空；\n");
        sb.append("- 只使用本段给出的数据，不复述数据段之外的任何信息；数据不全时如实下调 dataCoverage。\n");
        sb.append("## 任务\n");
        sb.append("请依据以上数据段，按系统指令输出结构化专家意见。\n");
        return sb.toString();
    }

    /** 数值渲染：null/NaN/Infinity → 「（缺失）」，其余原样（不四舍五入、不补零）。 */
    private static String fmt(Double value) {
        if (value == null || value.isNaN() || value.isInfinite()) {
            return MISSING;
        }
        return String.valueOf(value);
    }

    /** 百分比渲染：null/NaN → 「（缺失）」，否则带符号百分数（+1.23%）。 */
    private static String fmtPct(Double value) {
        if (value == null || value.isNaN() || value.isInfinite()) {
            return MISSING;
        }
        return String.format("%+.2f%%", value);
    }

    /** 字符串渲染：空白 → 「（缺失）」。 */
    private static String safe(String value) {
        return value == null || value.isBlank() ? MISSING : value.trim();
    }
}
