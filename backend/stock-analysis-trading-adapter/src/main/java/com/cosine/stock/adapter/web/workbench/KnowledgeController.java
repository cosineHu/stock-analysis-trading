package com.cosine.stock.adapter.web.workbench;

import com.cosine.stock.app.knowledge.KnowledgeExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.KnowledgeErrors;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 研究知识库（§10.9 雏形）：reports 的知识化视图——列表/详情/结构化结论写入。
 * 返回风格：裸投影（ADR-0009 二分，workbench 查询面）；写端点 ADMIN fail-closed
 * （KNOW-403 → 403），报告不存在复用 REPORT-NF（→ 404）。
 */
@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {

    private final KnowledgeExe knowledge;
    private final UserContextResolver users;

    public KnowledgeController(KnowledgeExe knowledge, UserContextResolver users) {
        this.knowledge = knowledge;
        this.users = users;
    }

    /** 知识库列表：{items:[{id,period,trade_date,title,has_conclusion,conclusion}], total}。 */
    @GetMapping("/entries")
    public Map<String, Object> list(@RequestParam(defaultValue = "100") int limit) {
        List<KnowledgeExe.EntryView> items = knowledge.list(limit);
        return Map.of("items", items, "total", items.size());
    }

    /** 知识库详情：{entry:{...}, content_html}（正文受控渲染由前端 sandbox 承担）。 */
    @GetMapping("/entries/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        // 用户体系 v2：知识库条目为公共只读面（GET），写结论（PUT）仍认证挂 userId
        KnowledgeExe.DetailView detail = knowledge.detail(id);
        return Map.of("entry", detail.entry(), "content_html", detail.contentHtml());
    }

    /**
     * 写结构化结论（ADMIN）：{win_rate, cumulative_return, benchmark, summary?} →
     * {entry:{...含 conclusion}}。fail-closed：win_rate ∈ [0,1]、benchmark 必填。
     */
    @PutMapping("/entries/{id}/conclusion")
    public Map<String, Object> putConclusion(@PathVariable String id,
                                             @RequestBody Map<String, Object> body) {
        long userId = users.currentUserId();
        KnowledgeExe.ConclusionInput input = new KnowledgeExe.ConclusionInput(
                doubleOf(body.get("win_rate")),
                doubleOf(body.get("cumulative_return")),
                str(body.get("benchmark")),
                str(body.get("summary")));
        KnowledgeExe.EntryView entry = knowledge.putConclusion(id, userId, input);
        return Map.of("ok", true, "entry", entry);
    }

    private static Double doubleOf(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw KnowledgeErrors.schemaInvalid("数值字段不合法: " + raw);
        }
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }
}
