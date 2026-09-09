package com.cosine.stock.domain.report;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.ReportErrors;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;

/**
 * AI 日报领域模型（票 M5-03；spec Q4：PG reports 表聚合面）——轻量 record +
 * fail-closed 构造校验，不知道：HTTP、存储、渲染（渲染在 app 层 ReportRenderExe）。
 *
 * <p>时段存储编码三档（V24 CHECK 同集）：{@link #PERIOD_MORNING} /
 * {@link #PERIOD_MIDDAY} / {@link #PERIOD_CLOSE}，与编排产物 {@code AnalysisReport}
 * 的中文三档（盘前/午盘/盘后）经 {@link #periodCode} 映射（票04 落库链调用；
 * 未知标签 fail-closed 400，不静默归 close）。
 *
 * <p>UNIQUE(period, trade_date)：同日同时段一份日报（V24 迁移头）——id 由服务端
 * 门房生成（32 位 hex，{@code MiningRunExe} run_id 同款），PK 冲突即重复落库
 * fail-closed。created_at/updated_at 由存储面维护，构造时允许 null（落库前态）。
 */
public record Report(
        String id,
        String period,
        LocalDate tradeDate,
        String title,
        String contentHtml,
        Provenance provenance,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    /** 时段存储编码三档（V24 ck_reports_period 同集）。 */
    public static final String PERIOD_MORNING = "morning";
    public static final String PERIOD_MIDDAY = "midday";
    public static final String PERIOD_CLOSE = "close";

    private static final Set<String> PERIODS = Set.of(PERIOD_MORNING, PERIOD_MIDDAY, PERIOD_CLOSE);

    /** 编码 → 中文标签（列表投影/模板标题面）。 */
    public static final Map<String, String> PERIOD_LABELS = Map.of(
            PERIOD_MORNING, "盘前",
            PERIOD_MIDDAY, "午盘",
            PERIOD_CLOSE, "盘后");

    /**
     * 编排产物中文时段标签 → 存储编码（盘前/午盘/盘后 → morning/midday/close）。
     * fail-closed：null/空白/未知标签一律 {@code ReportErrors.PARAM_INVALID} 400
     * ——时段是 UNIQUE(period, trade_date) 的半键，不允许静默归档。
     */
    public static String periodCode(String label) {
        if (label == null || label.isBlank()) {
            throw new BizException(ReportErrors.PARAM_INVALID, "报告时段缺失");
        }
        String trimmed = label.trim();
        for (Map.Entry<String, String> entry : PERIOD_LABELS.entrySet()) {
            if (entry.getValue().equals(trimmed)) {
                return entry.getKey();
            }
        }
        if (PERIODS.contains(trimmed)) {
            return trimmed;   // 已是编码（幂等：票04 可能拿到编码态直接落库）
        }
        throw new BizException(ReportErrors.PARAM_INVALID,
                "未知报告时段: " + ReportErrors.safe(trimmed));
    }

    /** 时段编码 → 中文标签（未知编码 fail-closed——CHECK 集外只可能是脏写）。 */
    public String periodLabel() {
        String label = PERIOD_LABELS.get(period);
        if (label == null) {
            throw new BizException(ReportErrors.PARAM_INVALID,
                    "未知报告时段编码: " + ReportErrors.safe(String.valueOf(period)));
        }
        return label;
    }

    /** fail-closed 构造校验：id/时段/交易日/正文/provenance 必备面。 */
    public Report {
        if (id == null || id.isBlank()) {
            throw new BizException(ReportErrors.PARAM_INVALID, "报告 id 缺失");
        }
        if (period == null || !PERIODS.contains(period)) {
            throw new BizException(ReportErrors.PARAM_INVALID,
                    "非法报告时段: " + ReportErrors.safe(String.valueOf(period)));
        }
        if (tradeDate == null) {
            throw new BizException(ReportErrors.PARAM_INVALID, "报告交易日缺失");
        }
        if (contentHtml == null || contentHtml.isBlank()) {
            throw new BizException(ReportErrors.PARAM_INVALID, "报告正文缺失");
        }
        if (provenance == null) {
            throw new BizException(ReportErrors.PARAM_INVALID, "报告披露五元组缺失");
        }
    }
}
