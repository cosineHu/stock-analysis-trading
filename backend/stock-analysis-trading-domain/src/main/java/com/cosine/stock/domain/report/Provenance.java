package com.cosine.stock.domain.report;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 披露五元组值对象（票 M5-03；spec 决议 6、§10.7 强制）：报告级产物溯源——
 * 数据覆盖率/置信度/生成时间/模型标识/风险提示。随 {@link Report} 落库为
 * provenance jsonb（键名 data_coverage/confidence/generated_at/model/risk_notice，
 * 序列化面在 infrastructure 仓储）并渲染进报告页横幅。
 *
 * <p><b>fail-closed 口径</b>（工单硬约束）：五元组任一缺失（null/空白）不静默补零
 * ——{@link #missingFields()} 如实列出缺失项，渲染层据以占位「（缺失）」并在报告
 * 顶部标「披露不完整」。字段允许 null 是因为五元组由编排产物聚合而来（票04），
 * 聚合源缺失（如全部专家降级）时报告仍须落库留证，只是披露面如实残缺。
 *
 * <p>纯值对象：不知道 HTTP、存储、渲染（domain 无 Spring，同 {@code MonitorRuleFields} 风格）。
 */
public record Provenance(
        /** 数据覆盖率：报告级聚合（专家 coverage 的汇总视图，0.0..1.0）；null = 不可得。 */
        Double dataCoverage,
        /** 置信度（HIGH/MEDIUM/LOW 汇总视图；原样字符串）。 */
        String confidence,
        /** 生成时间（报告落定时刻）。 */
        Instant generatedAt,
        /** 模型标识（如实，如 deepseek-ai/DeepSeek-V4-Flash——spec Q5）。 */
        String model,
        /** 风险提示（报告级汇总文本，专家 risks 的合并视图）。 */
        String riskNotice) {

    /** 缺失字段中文名清单（渲染横幅占位与「披露不完整」标记的判定面）。 */
    public List<String> missingFields() {
        List<String> missing = new ArrayList<>();
        if (dataCoverage == null) {
            missing.add("数据覆盖率");
        }
        if (confidence == null || confidence.isBlank()) {
            missing.add("置信度");
        }
        if (generatedAt == null) {
            missing.add("生成时间");
        }
        if (model == null || model.isBlank()) {
            missing.add("模型标识");
        }
        if (riskNotice == null || riskNotice.isBlank()) {
            missing.add("风险提示");
        }
        return List.copyOf(missing);
    }

    /** 五元组是否完整（完整 = 缺失清单为空）。 */
    public boolean isComplete() {
        return missingFields().isEmpty();
    }
}
