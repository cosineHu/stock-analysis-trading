package com.cosine.stock.adapter.web.tsp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.regime.RegimeBuilderExe;
import com.cosine.stock.app.research.ResearchArtifactStore;
import com.cosine.stock.app.research.ResearchArtifactStore.Artifact;
import com.cosine.stock.app.research.ResearchArtifactStore.Context;
import com.cosine.stock.app.research.ResearchArtifactStore.Evidence;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.app.watchlist.WatchlistExe;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 研究工件 API（M12-P2 票；VT "research that outlives the chat"）：
 * 把一次判断连同它当时的依据冻结成版本化快照。
 *
 * <p>四端点：列表（subject 分组摘要）/ 某 subject 版本序列 / 创建（context
 * 由<b>服务端</b>取当下 regime latest + 自选数填充——快照时刻的真实环境）/
 * 全史导出 markdown。快照 append-only（无删改端点——「当时真的这么想」的
 * 留痕价值；定时自动留痕归 AI 日报既有面，不在此做）。
 *
 * <p>来源 source 四值（research/assistant/daily/manual）只作<b>溯源徽章</b>：
 * MVP 固化 = 表单粘贴结论 + 来源记录；三源页面一键预填（自动带出末条助手
 * 结论/日报 core 段）留后续票——偏差如实入册设计稿§P2。
 */
@RestController
@RequestMapping("/api/research-artifacts")
public class ResearchArtifactTspController {

    /** 允许的来源值（溯源徽章；unknown 值拒绝——不造来源）。 */
    static final Set<String> SOURCES = Set.of("research", "assistant", "daily", "manual");

    private final ResearchArtifactStore store;
    private final RegimeBuilderExe regimeBuilderExe;
    private final WatchlistExe watchlistExe;
    private final UserContextResolver users;

    public ResearchArtifactTspController(ResearchArtifactStore store,
                                         RegimeBuilderExe regimeBuilderExe,
                                         WatchlistExe watchlistExe,
                                         UserContextResolver users) {
        this.store = store;
        this.regimeBuilderExe = regimeBuilderExe;
        this.watchlistExe = watchlistExe;
        this.users = users;
    }

    /** GET 列表：subject 分组摘要（count/latest_version/latest_title，倒序）。 */
    @GetMapping
    public Map<String, Object> list() {
        long userId = users.currentUserId();
        List<Map<String, Object>> subjects = store.subjects(userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subjects", subjects);
        out.put("total", subjects.size());
        return out;
    }

    /** GET 某 subject 版本序列（version 降序）。 */
    @GetMapping("/{subject}")
    public Map<String, Object> versions(@PathVariable String subject) {
        long userId = users.currentUserId();
        List<Artifact> versions = store.bySubject(userId, subject);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subject", subject);
        out.put("versions", versions);
        out.put("total", versions.size());
        return out;
    }

    /**
     * POST 创建快照：结论 + 证据清单 + missing 如实；context（phase/state/
     * watch_count/as_of_date）服务端取当下真实值——快照时刻环境不可复现，
     * 必须当场冻结。subject 同名自动 version+1。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        long userId = users.currentUserId();
        String subject = str(body.get("subject"));
        if (subject.isBlank() || subject.length() > 64) {
            throw new BizException("ARTIFACT-001", "subject 必填且 ≤64 字符");
        }
        String source = str(body.get("source"));
        if (!SOURCES.contains(source)) {
            throw new BizException("ARTIFACT-002",
                    "source 须为 " + SOURCES + " 之一: " + source);
        }
        String conclusion = str(body.get("conclusion"));
        if (conclusion.isBlank()) {
            throw new BizException("ARTIFACT-003", "conclusion 必填（留痕无正文 = 没有留痕）");
        }
        if (conclusion.length() > ResearchArtifactStore.MAX_CONCLUSION) {
            throw new BizException("ARTIFACT-004",
                    "conclusion 超长（上限 " + ResearchArtifactStore.MAX_CONCLUSION + " 字符）");
        }
        String title = str(body.get("title"));
        if (title.length() > 80) {
            throw new BizException("ARTIFACT-005", "title ≤80 字符");
        }

        // 证据清单：kind+ref 双非空才收（半条证据 = 编造证据）
        List<?> rawEvidence = body.get("evidence") instanceof List<?> l ? l : List.of();
        if (rawEvidence.size() > ResearchArtifactStore.MAX_EVIDENCE) {
            throw new BizException("ARTIFACT-006",
                    "evidence 超限（上限 " + ResearchArtifactStore.MAX_EVIDENCE + " 条）");
        }
        List<Evidence> evidence = rawEvidence.stream()
                .filter(o -> o instanceof Map<?, ?> m
                        && str(m.get("kind")).length() > 0
                        && str(m.get("ref")).length() > 0)
                .map(o -> (Map<?, ?>) o)
                .map(m -> new Evidence(str(m.get("kind")), str(m.get("ref"))))
                .toList();
        // missing 如实：用户没填就是「无」，不造「完整」假象
        List<String> missing = (body.get("missing") instanceof List<?> ml)
                ? ml.stream().map(ResearchArtifactTspController::str)
                        .filter(s -> !s.isBlank())
                        .toList()
                : List.of();

        Artifact saved = store.add(userId, new Artifact(null, subject,
                title, source, conclusion, evidence, missing,
                currentContext(userId), 0, 0));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", saved);
        return out;
    }

    /** GET 导出：某 subject 全史 markdown（text/markdown 下载）。 */
    @GetMapping("/{subject}/export")
    public ResponseEntity<byte[]> export(@PathVariable String subject) {
        long userId = users.currentUserId();
        String md = store.exportMarkdown(userId, subject);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8"))
                .header("Content-Disposition",
                        "attachment; filename*=UTF-8''" + java.net.URLEncoder
                                .encode("artifact-" + subject + ".md",
                                        java.nio.charset.StandardCharsets.UTF_8))
                .body(md.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 快照时刻环境（regime latest + 自选数；regime 未算如实 null——不猜）。 */
    private Context currentContext(long userId) {
        Object row = regimeBuilderExe.latestQuery().get("row");
        String phase = null;
        String state = null;
        String asOf = null;
        if (row instanceof Map<?, ?> m) {
            phase = m.get("phase") == null ? null : String.valueOf(m.get("phase"));
            state = m.get("state") == null ? null : String.valueOf(m.get("state"));
            asOf = m.get("date") == null ? null : String.valueOf(m.get("date"));
        }
        Integer watchCount = null;
        try {
            watchCount = watchlistExe.listEntries().size();
        } catch (RuntimeException e) {
            // 自选读失败不挡快照——watch_count 如实 null（missing evidence 同精神）
        }
        return new Context(phase, state, watchCount, asOf);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
