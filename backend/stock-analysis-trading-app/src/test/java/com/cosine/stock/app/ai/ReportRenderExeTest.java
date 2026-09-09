package com.cosine.stock.app.ai;

import com.cosine.stock.app.ai.expert.ExpertOpinion;
import com.cosine.stock.domain.report.Provenance;
import org.junit.jupiter.api.Test;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 渲染器单测（票 M5-03）：classpath 模板 {@code report_close.html} 关键段断言——
 * 标题行 / 披露五元组横幅（§10.7）/ 披露不完整警示（fail-closed 占位「（缺失）」，
 * 不静默补零）/ 信号分布计数（DSA 信号行移植）/ dashboard 四段标题 / 逐专家段 /
 * th:text 转义面（观点含 HTML 元素不逃逸）。真实模板渲染（生产 TemplateEngine 装配）。
 */
class ReportRenderExeTest {

    /** 生产同款模板解析装配（真实模板，不 mock 引擎；SpringTemplateEngine/SpEL 同生产）。 */
    private static TemplateEngine productionEngine() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        resolver.setCacheable(false);
        TemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        return engine;
    }

    private final ReportRenderExe exe = new ReportRenderExe(productionEngine());

    /** 完整产物（wire 形态：period/tradeDate 中文三档 + YYYY-MM-DD，attach 后形状）。 */
    private AnalysisReport fullReport() {
        ExpertOpinion technical = new ExpertOpinion();
        technical.expertId = "technical";
        technical.title = "趋势完好";
        technical.viewpoint = "均线多头排列，回踩不破支撑";
        technical.confidence = "HIGH";
        technical.dataCoverage = 0.9;
        technical.risks = List.of("追高风险");
        technical.raw = "";
        technical.degraded = false;
        ExpertOpinion intel = new ExpertOpinion();
        intel.expertId = "intel";
        intel.title = "舆情偏多";
        intel.viewpoint = "无重大利空";
        intel.confidence = "MEDIUM";
        intel.dataCoverage = 0.6;
        intel.risks = List.of();
        intel.raw = "";
        intel.degraded = false;
        return new AnalysisReport(
                "2026-09-09", "盘后",
                "四专家方向一致看多，分歧点：无",
                new AnalysisReport.SignalDistribution("technical,intel", "无", "无"),
                new AnalysisReport.Dashboard(
                        "新闻舆情要点与风险提示汇总",
                        "一句话方向：谨慎看多，仓位建议六成",
                        "关键价位 12.5 支撑 / 13.8 压力，进场回踩分批，止损 12.2",
                        "趋势多头、量能温和放大，只引用专家引用过的数据"),
                List.of(technical, intel));
    }

    private Provenance fullProvenance() {
        return new Provenance(0.75, "HIGH", Instant.parse("2026-09-09T15:35:00Z"),
                "deepseek-ai/DeepSeek-V4-Flash", "盘面波动放大，注意仓位控制");
    }

    @Test
    void rendersTitleSignalCountsDashboardAndProvenanceBanner() {
        String html = exe.render(fullReport(), fullProvenance());

        // 标题行（DSA 标题行移植：交易日 + 时段）
        assertThat(html).contains("AI 多专家日报");
        assertThat(html).contains("2026-09-09");
        assertThat(html).contains("盘后");

        // 披露五元组横幅（§10.7：覆盖率/置信度/生成时间/模型标识/风险提示）
        assertThat(html).contains("数据覆盖率");
        assertThat(html).contains("75%");
        assertThat(html).contains("置信度");
        assertThat(html).contains("HIGH");
        assertThat(html).contains("生成时间");
        assertThat(html).contains("模型标识");
        assertThat(html).contains("deepseek-ai/DeepSeek-V4-Flash");
        assertThat(html).contains("风险提示");
        assertThat(html).contains("盘面波动放大，注意仓位控制");
        // 五元组完整：无「披露不完整」警示、无「（缺失）」占位
        assertThat(html).doesNotContain("披露不完整");
        assertThat(html).doesNotContain(ReportRenderExe.MISSING);

        // 综合总结 + 信号分布计数（buy=2、watch=0、sell=0）
        assertThat(html).contains("四专家方向一致看多，分歧点：无");
        assertThat(html).contains("信号分布");
        assertThat(html).contains(">2</span>");

        // dashboard 四段标题（DSA Dashboard 移植四段齐备）
        assertThat(html).contains("情报面");
        assertThat(html).contains("核心结论");
        assertThat(html).contains("作战计划");
        assertThat(html).contains("数据视角");
        assertThat(html).contains("关键价位 12.5 支撑 / 13.8 压力");

        // 逐专家段（DSA 逐标的段的信息结构）+ 数据来源披露尾注
        assertThat(html).contains("专家意见");
        assertThat(html).contains("technical");
        assertThat(html).contains("均线多头排列，回踩不破支撑");
        assertThat(html).contains("数据来源披露");
        assertThat(html).contains("不构成投资建议");
    }

    @Test
    void missingProvenanceFieldsFailClosedWithDisclosureWarning() {
        // 五元组缺三：覆盖率/生成时间/风险提示 → 占位「（缺失）」+ 顶部披露不完整
        String html = exe.render(fullReport(),
                new Provenance(null, "LOW", null, "deepseek-ai/DeepSeek-V4-Flash", " "));

        assertThat(html).contains("披露不完整");
        assertThat(html).contains(ReportRenderExe.MISSING);
        // 缺失字段占位、在场字段如实（不静默补零：覆盖率无 0% 兜底）
        assertThat(html).doesNotContain(">0%</span>");
        assertThat(html).contains("LOW");
        assertThat(html).contains("deepseek-ai/DeepSeek-V4-Flash");
    }

    @Test
    void signalCampsWithoutExpertsCountZero() {
        // 全阵营「无」→ 买/观/卖计数全 0（DSA 信号行同语义）
        AnalysisReport report = new AnalysisReport(
                "2026-09-09", "午盘", "全专家观望",
                new AnalysisReport.SignalDistribution("无", "technical", "无"),
                new AnalysisReport.Dashboard("a", "b", "c", "d"),
                List.of());
        String html = exe.render(report, fullProvenance());
        // 观望=1、买/卖=0：三个 chip 计数在场
        assertThat(html).contains("买入：");
        assertThat(html).contains("观望：");
        assertThat(html).contains("卖出：");
        assertThat(html).contains(">1</span>");
        // 无专家挂载 → 逐专家段整段不出现
        assertThat(html).doesNotContain("专家意见");
    }

    @Test
    void expertTextIsEscapedAndDegradedFlagged() {
        ExpertOpinion degraded = new ExpertOpinion();
        degraded.expertId = "risk";
        degraded.title = "视角缺失（降级）";
        degraded.viewpoint = "<script>alert('x')</script>";
        degraded.confidence = "LOW";
        degraded.dataCoverage = 0.0;
        degraded.risks = List.of("fan-out 超时或异常，本视角降级");
        degraded.raw = "";
        degraded.degraded = true;
        AnalysisReport report = new AnalysisReport(
                "2026-09-09", "盘前", "risk 视角降级",
                new AnalysisReport.SignalDistribution("无", "无", "无"),
                new AnalysisReport.Dashboard("a", "b", "c", "d"),
                List.of(degraded));

        String html = exe.render(report, fullProvenance());
        // th:text 转义：HTML 元素不逃逸为可执行标记（前端 iframe sandbox 第二层）
        assertThat(html).doesNotContain("<script>alert");
        assertThat(html).contains("&lt;script&gt;alert");
        // 降级徽标如实（编排降级不伪装完整视角）
        assertThat(html).contains("视角降级");
    }
}
