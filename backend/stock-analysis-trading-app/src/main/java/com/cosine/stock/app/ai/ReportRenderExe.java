package com.cosine.stock.app.ai;

import com.cosine.stock.app.ai.expert.ExpertInputPack;
import com.cosine.stock.app.ai.expert.ExpertOpinion;
import com.cosine.stock.domain.report.Provenance;
import org.springframework.stereotype.Component;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * AI 日报 Thymeleaf 渲染器（票 M5-03；DSA templates/report_markdown.j2 资产移植，
 * ADR-0008）：纯函数面 {@link #render}——{@code AnalysisReport + Provenance → HTML
 * 字符串}，无 IO、无状态（TemplateEngine 自持，标准方言；classpath 模板
 * {@code templates/report_close.html}，信息结构对齐 DSA j2：标题行/信号分布汇总/
 * dashboard 四段/逐专家明细段/数据来源披露尾注）。
 *
 * <p><b>fail-closed 披露面</b>（工单硬约束）：五元组（{@link Provenance}）任一缺失
 * 渲染占位「（缺失）」并在报告顶部标「披露不完整」——不静默补零；dashboard 四段与
 * summary 的空白同样占位（{@code AnalysisOrchestrateExe.attach} 已兜底，本渲染器
 * 二次兜底保证纯函数面对任意 wire 形态不产 NPE）。
 *
 * <p><b>转义面</b>：模板全部 {@code th:text} 输出（Thymeleaf HTML 转义），专家观点
 * 等文本段中的 HTML 元素不逃逸——正文存储为渲染结果、前端 iframe sandbox 受控渲染
 * （extensions 页），双层防御。密钥零进入：模型标识只显式名（spec Q5），无凭证字段。
 */
@Component
public class ReportRenderExe {

    /** fail-closed 占位（与编排层 MISSING 同值：缺数据不补零，如实标注）。 */
    public static final String MISSING = ExpertInputPack.MISSING;

    /** 生成时间展示格式（系统时区，分钟粒度）。 */
    private static final DateTimeFormatter GENERATED_AT_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final TemplateEngine engine;

    /** 生产装配：classpath {@code templates/report_close.html}（缓存开启）。
     *  {@link SpringTemplateEngine}（starter 内 thymeleaf-spring6，SpEL 求值）——
     *  纯 {@code org.thymeleaf.TemplateEngine} 走 OGNL（optional 依赖，不在 classpath）。 */
    public ReportRenderExe() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        resolver.setCacheable(true);
        TemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        this.engine = engine;
    }

    /** 测试装配（模板解析面可替换）。 */
    ReportRenderExe(TemplateEngine engine) {
        this.engine = engine;
    }

    /**
     * 渲染入口：结构化产物 + 披露五元组 → 完整 HTML 文档（自家模板输出，无不受信
     * 输入内插；写端 = 票04 编排链，读端 = 前端 sandbox 受控渲染）。
     */
    public String render(AnalysisReport report, Provenance provenance) {
        if (report == null) {
            throw new IllegalArgumentException("缺少结构化报告产物");
        }
        if (provenance == null) {
            throw new IllegalArgumentException("缺少披露五元组");
        }
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("title", "🎯 AI 多专家日报");
        model.put("tradeDate", textOrMissing(report.tradeDate()));
        model.put("periodLabel", periodLabel(report.period()));
        model.put("summary", textOrMissing(report.summary()));
        model.put("disclosureIncomplete", !provenance.isComplete());

        // 五元组横幅（fail-closed：缺一占位「（缺失）」）
        model.put("coverageText", coverageText(provenance.dataCoverage()));
        model.put("confidenceText", textOrMissing(provenance.confidence()));
        model.put("generatedAtText", provenance.generatedAt() == null
                ? MISSING : GENERATED_AT_FORMAT.format(provenance.generatedAt()));
        model.put("modelText", textOrMissing(provenance.model()));
        model.put("riskNoticeText", textOrMissing(provenance.riskNotice()));

        // 信号分布汇总（DSA 信号行移植：买/观/卖计数，「无」不计）
        AnalysisReport.SignalDistribution dist = report.signalDistribution();
        model.put("signalBuy", signalCount(dist == null ? null : dist.buy()));
        model.put("signalWatch", signalCount(dist == null ? null : dist.watch()));
        model.put("signalSell", signalCount(dist == null ? null : dist.sell()));

        // dashboard 四段（DSA Dashboard 移植；空白段如实占位）
        AnalysisReport.Dashboard dash = report.dashboard();
        model.put("intelligence", dash == null ? MISSING : textOrMissing(dash.intelligence()));
        model.put("coreConclusion", dash == null ? MISSING : textOrMissing(dash.coreConclusion()));
        model.put("battlePlan", dash == null ? MISSING : textOrMissing(dash.battlePlan()));
        model.put("dataPerspective", dash == null ? MISSING : textOrMissing(dash.dataPerspective()));

        // 逐专家意见段（DSA 逐标的段的信息结构；编排挂载缺失时整段不出现）
        model.put("experts", expertRows(report.experts()));

        Context context = new Context(Locale.SIMPLIFIED_CHINESE);
        context.setVariables(model);
        return engine.process("report_close", context);
    }

    // ─────────────────────────────────────────────── 视图归一（fail-closed）

    /** null/空白 → 「（缺失）」；其余 trim 原样（模板面零判空逻辑）。 */
    private static String textOrMissing(String text) {
        return text == null || text.isBlank() ? MISSING : text.trim();
    }

    /** 覆盖率视图：null/越界不可判 → 占位；0.82 → 「82%」。 */
    private static String coverageText(Double coverage) {
        if (coverage == null || coverage.isNaN() || coverage.isInfinite()) {
            return MISSING;
        }
        double clamped = Math.max(0.0, Math.min(1.0, coverage));
        return Math.round(clamped * 100) + "%";
    }

    /** 时段标签（盘前/午盘/盘后原样；空白占位）。 */
    private static String periodLabel(String period) {
        return textOrMissing(period);
    }

    /** 信号阵营计数：「无」/空白/占位 → 0；逗号分隔专家 id 计数（AnalysisReport schema 口径）。 */
    static int signalCount(String camp) {
        if (camp == null || camp.isBlank()) {
            return 0;
        }
        int count = 0;
        for (String token : camp.split("[,，、;；]")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty() && !ExpertInputPack.MISSING.equals(trimmed) && !"无".equals(trimmed)) {
                count++;
            }
        }
        return count;
    }

    /** 专家行视图（degraded 如实标注；risk 列表逐条转义输出）。 */
    static List<Map<String, Object>> expertRows(List<ExpertOpinion> experts) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (experts == null) {
            return rows;
        }
        for (ExpertOpinion op : experts) {
            if (op == null) {
                continue;
            }
            Map<String, Object> row = new HashMap<>();
            row.put("id", textOrMissing(op.expertId));
            row.put("title", textOrMissing(op.title));
            row.put("viewpoint", textOrMissing(op.viewpoint));
            row.put("confidence", op.confidence == null || op.confidence.isBlank()
                    ? MISSING : op.confidence.trim());
            row.put("coverage", coverageText(op.dataCoverage));
            row.put("degraded", op.degraded);
            row.put("risks", op.risks == null ? List.of()
                    : op.risks.stream().map(ReportRenderExe::textOrMissing).toList());
            rows.add(row);
        }
        return rows;
    }
}
