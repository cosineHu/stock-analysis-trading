package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.ReportErrors;
import com.cosine.stock.domain.report.Provenance;
import com.cosine.stock.domain.report.Report;
import com.cosine.stock.infrastructure.storage.report.ReportRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 日报只读端点（票 M5-03；TSP vendored 前端无日报页，API 形状自定义、safe()
 * 沿袭 MiningTspController）：GET /api/ai/reports 列表（trade_date DESC 分页，
 * 默认 size=20）+ GET /api/ai/reports/{id} 详情（content_html + provenance）。
 *
 * <p><b>写入端点不在此票</b>：落库归票04 调度编排链（app 层直接调仓储），本控制器
 * 纯只读薄面。content_html 为 Thymeleaf 渲染结果（自家模板输出，非不受信输入），
 * 前端按 text/html 由 extensions 页 iframe sandbox 受控渲染；404 面（不存在，
 * {@code ReportErrors.REPORT_NOT_FOUND}）不泄露任何额外信息。系统级产物（V24 头）：
 * 登录即可读（WebSecurityConfig anyRequest.authenticated 承载），无用户隔离谓词。
 */
@RestController
@RequestMapping("/api/ai/reports")
public class ReportTspController {

    /** 分页护栏（MiningTspController limit 面同风格：fail-closed 400）。 */
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_PAGE_SIZE = 20;

    private final ReportRepository reports;
    private final UserContextResolver users;

    public ReportTspController(ReportRepository reports, UserContextResolver users) {
        this.reports = reports;
        this.users = users;
    }

    /** 列表（分页 trade_date DESC）：{items, page, size, total}。 */
    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        users.currentUserId();   // 登录门面（WebSecurityConfig 已拦，纵深一致）
        if (page < 0) {
            throw new BizException(ReportErrors.PARAM_INVALID, "page 必须非负: " + page);
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new BizException(ReportErrors.PARAM_INVALID,
                    "size 必须在 1.." + MAX_PAGE_SIZE + " 内: " + size);
        }
        List<Map<String, Object>> items = reports.list(page, size).stream()
                .map(ReportTspController::projectItem).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("page", page);
        body.put("size", size);
        body.put("total", reports.count());
        return body;
    }

    /** 详情（content_html + provenance 五元组）；不存在 → 404（safe() 回显 id）。 */
    @GetMapping("/{reportId}")
    public Map<String, Object> detail(@PathVariable String reportId) {
        users.currentUserId();
        Report report = reports.findById(reportId)
                .orElseThrow(() -> ReportErrors.reportNotFound(reportId));
        Map<String, Object> out = projectItem(report);
        out.put("content_html", report.contentHtml());
        return out;
    }

    // ─────────────────────────────────────────────── 投影（snake_case，TSP 消费惯例）

    private static Map<String, Object> projectItem(Report report) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", report.id());
        out.put("period", report.period());
        out.put("period_label", report.periodLabel());
        out.put("trade_date", report.tradeDate() == null
                ? null : report.tradeDate().format(DateTimeFormatter.ISO_LOCAL_DATE));
        out.put("title", report.title());
        out.put("provenance", projectProvenance(report.provenance()));
        out.put("created_at", iso(report.createdAt()));
        out.put("updated_at", iso(report.updatedAt()));
        return out;
    }

    private static Map<String, Object> projectProvenance(Provenance provenance) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data_coverage", provenance.dataCoverage());
        out.put("confidence", provenance.confidence());
        out.put("generated_at", provenance.generatedAt() == null
                ? null : provenance.generatedAt().toString());
        out.put("model", provenance.model());
        out.put("risk_notice", provenance.riskNotice());
        out.put("complete", provenance.isComplete());
        return out;
    }

    private static String iso(OffsetDateTime time) {
        return time == null ? null
                : DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time);
    }
}
