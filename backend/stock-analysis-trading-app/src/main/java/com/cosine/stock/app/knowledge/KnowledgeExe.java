package com.cosine.stock.app.knowledge;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.client.exception.KnowledgeErrors;
import com.cosine.stock.client.exception.ReportErrors;
import com.cosine.stock.domain.report.Report;
import com.cosine.stock.infrastructure.storage.report.ReportRepository;
import com.cosine.stock.infrastructure.storage.user.UserRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 研究知识库（§10.9 雏形，2026-09-11）：回测结论/策略研究"文章化"的第一步——
 * 知识库视图挂在 reports 表（M5 三时段日报为初始文章载体，V28 预留的 conclusion
 * jsonb 本票投用）：列表/详情/结构化结论写入（ADMIN，胜率/累乘收益/对照基准）。
 * <b>零编造原则</b>：conclusion 无管道自动预填，仅显式写入；未写结论的条目
 * has_conclusion=false 如实呈现。
 *
 * <p>结论契约（conclusion jsonb）：{@code {win_rate, cumulative_return, benchmark,
 * summary?, written_at}}——win_rate ∈ [0,1] 小数口径；cumulative_return 任意数值
 * （正=盈利）；benchmark 对照基准名（如"沪深300"）。
 */
@Component
public class KnowledgeExe {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeExe.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 列表条数上限（知识库条目=日报行量级，单页足够）。 */
    static final int MAX_LIMIT = 200;
    /** 结论 summary 长度护栏。 */
    static final int SUMMARY_MAX = 2000;

    private final ReportRepository reports;
    private final UserRepository userRepository;

    public KnowledgeExe(ReportRepository reports, UserRepository userRepository) {
        this.reports = reports;
        this.userRepository = userRepository;
    }

    /** 条目视图（conclusion 已解析；null=未写结论）。 */
    public record EntryView(String id, String period, String title,
                            @JsonProperty("trade_date") LocalDate tradeDate,
                            @JsonProperty("has_conclusion") boolean hasConclusion,
                            Map<String, Object> conclusion) {
    }

    /** 详情视图（content_html 受控渲染由前端 iframe sandbox 承担）。 */
    public record DetailView(EntryView entry, String contentHtml) {
    }

    /** 结论写入命令（fail-closed 校验后的合法形态）。 */
    public record ConclusionInput(Double winRate, Double cumulativeReturn, String benchmark,
                                  String summary) {
    }

    /** 知识库列表（trade_date 新→旧）。 */
    public List<EntryView> list(int limit) {
        return reports.listKnowledge(Math.min(Math.max(limit, 1), MAX_LIMIT)).stream()
                .map(KnowledgeExe::entryOf)
                .toList();
    }

    /** 知识库详情（不存在 → REPORT-NF 404，注册表已登记）。 */
    public DetailView detail(String reportId) {
        Report report = reports.findById(reportId)
                .orElseThrow(() -> notFound(reportId));
        ReportRepository.KnowledgeEntry entry = reports.findKnowledgeById(reportId)
                .orElseThrow(() -> notFound(reportId));
        return new DetailView(entryOf(entry), report.contentHtml());
    }

    /** 写结构化结论（ADMIN；fail-closed 校验：win_rate ∈ [0,1]、benchmark 非空）。 */
    public EntryView putConclusion(String reportId, long userId, ConclusionInput input) {
        requireAdmin(userId);
        if (input == null || input.winRate() == null || input.cumulativeReturn() == null
                || input.winRate() < 0 || input.winRate() > 1
                || !Double.isFinite(input.winRate()) || !Double.isFinite(input.cumulativeReturn())) {
            throw KnowledgeErrors.schemaInvalid(
                    "win_rate 须为 [0,1] 小数、cumulative_return 须为数值");
        }
        String benchmark = input.benchmark() == null ? "" : input.benchmark().strip();
        if (benchmark.isEmpty() || benchmark.length() > 64) {
            throw KnowledgeErrors.schemaInvalid("benchmark 必填且 ≤64 字符（对照基准名）");
        }
        String summary = input.summary() == null ? "" : input.summary().strip();
        if (summary.length() > SUMMARY_MAX) {
            throw KnowledgeErrors.schemaInvalid("summary 超 " + SUMMARY_MAX + " 字符");
        }
        if (reports.findKnowledgeById(reportId).isEmpty()) {
            throw notFound(reportId);
        }
        String json = conclusionJson(input, benchmark, summary);
        if (reports.updateConclusion(reportId, json) == 0) {
            throw notFound(reportId);
        }
        log.info("knowledge conclusion written: report={} by user={}", reportId, userId);
        return entryOf(reports.findKnowledgeById(reportId).orElseThrow());
    }

    // ─────────────────────────────────────────────── 小件

    private static BizException notFound(String reportId) {
        return new BizException(ReportErrors.REPORT_NOT_FOUND,
                "知识库条目不存在: " + reportId);
    }

    private static String conclusionJson(ConclusionInput input, String benchmark, String summary) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("win_rate", input.winRate());
        node.put("cumulative_return", input.cumulativeReturn());
        node.put("benchmark", benchmark);
        if (!summary.isEmpty()) {
            node.put("summary", summary);
        }
        node.put("written_at", Instant.now().toString());
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalStateException(e);   // 可控键值，序列化不可达
        }
    }

    static EntryView entryOf(ReportRepository.KnowledgeEntry entry) {
        Map<String, Object> conclusion = null;
        if (entry.conclusionJson() != null && !entry.conclusionJson().isBlank()) {
            try {
                conclusion = JSON.readValue(entry.conclusionJson(), Map.class);
            } catch (Exception e) {
                conclusion = Map.of("raw", entry.conclusionJson());   // 异形结论如实透传
            }
        }
        boolean has = conclusion != null && !conclusion.isEmpty();
        return new EntryView(entry.id(), entry.period(), entry.title(), entry.tradeDate(),
                has, conclusion);
    }

    /** ADMIN 判定（EventAdminCmdExe 同源：role=ADMIN status=ACTIVE）。 */
    private void requireAdmin(long userId) {
        boolean admin = userRepository.findByRoleAndStatusOrderByIdAsc("ADMIN", "ACTIVE").stream()
                .map(u -> u.getId())
                .anyMatch(id -> id != null && id == userId);
        if (!admin) {
            throw new BizException(KnowledgeErrors.FORBIDDEN, "仅 ADMIN 可写入知识库结论");
        }
    }
}
