package com.cosine.stock.app.research;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 研究工件存储（M12-P2 票；VT "research that outlives the chat" 语义）：
 * 把一次判断连同它当时的依据冻结成<b>版本化快照</b>——同 subject 追加版本
 * 序列（append-only，不删不改），missing evidence 保持可见。
 *
 * <p>文件 {@code {data.dir}/user_data/artifacts/{userId}/artifacts.json}（
 * {@link com.cosine.stock.app.ai.assistant.AssistantSessionStore} 同模式：
 * per-user 隔离、原子写、损坏降级空）。单用户上限 {@value #MAX_ARTIFACTS}
 * 条（裁尾保留最新）；快照本体不可变——「当时真的这么想」的留痕价值。
 *
 * <p>record 组件 camelCase 需 {@code @JsonProperty} 显式 snake 契约键
 * （Jackson3 按 accessor 名序列化——AGENTS.md 工程约定）。
 */
@Component
public class ResearchArtifactStore {

    private static final Logger log = LoggerFactory.getLogger(ResearchArtifactStore.class);
    private static final String FILENAME = "artifacts.json";

    /** 单用户快照上限（裁尾保留最新——廉价护栏防单文件无限膨胀）。 */
    public static final int MAX_ARTIFACTS = 200;
    /** 证据条数上限。 */
    public static final int MAX_EVIDENCE = 20;
    /** 结论正文上限（字符）。 */
    public static final int MAX_CONCLUSION = 4000;

    /** 证据条（来源徽章的留存形态：kind=regime/signal/monitor/levels/report/…）。 */
    public record Evidence(String kind, String ref) {
    }

    /** 快照时刻的环境快照（服务端取当下真实值填充，非用户手工填）。 */
    public record Context(
            @JsonProperty("phase") String phase,
            @JsonProperty("state") String state,
            @JsonProperty("watch_count") Integer watchCount,
            @JsonProperty("as_of_date") String asOfDate) {
    }

    /** 研究工件（不可变快照；version 同 subject 自增序列）。 */
    public record Artifact(
            String id,
            String subject,
            String title,
            String source,
            String conclusion,
            List<Evidence> evidence,
            List<String> missing,
            Context context,
            int version,
            @JsonProperty("created_at") long createdAt) {
    }

    private final Path baseDir;
    private final Object jsonLock = new Object();

    public ResearchArtifactStore(DataProperties dataProperties) {
        this.baseDir = Path.of(dataProperties.getDir(), "user_data", "artifacts");
    }

    Path fileFor(long userId) {
        return baseDir.resolve(String.valueOf(userId)).resolve(FILENAME);
    }

    /** 读取全量（createdAt 升序）；文件不存在/损坏返回空表（历史读不出不该挡列表页）。 */
    public List<Artifact> load(long userId) {
        Path file = fileFor(userId);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            Artifact[] arr = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(file.toFile(), Artifact[].class);
            List<Artifact> out = new ArrayList<>(List.of(arr));
            out.sort(Comparator.comparingLong(Artifact::createdAt));
            return out;
        } catch (IOException | RuntimeException e) {
            log.warn("research artifacts 文件损坏, 视为空: userId={} err={}", userId, e.toString());
            return List.of();
        }
    }

    /**
     * 追加一条快照（同 subject version = 现有最大 +1）；容量裁尾保留最新。
     * 原子写（临时文件 + move）——半截文件会让整份研究史读不出。
     */
    public Artifact add(long userId, Artifact draft) {
        synchronized (jsonLock) {
            List<Artifact> all = new ArrayList<>(load(userId));
            int maxVersion = all.stream()
                    .filter(a -> a.subject().equals(draft.subject()))
                    .mapToInt(Artifact::version)
                    .max().orElse(0);
            Artifact saved = new Artifact(
                    draft.id() == null || draft.id().isBlank()
                            ? "art_" + UUID.randomUUID().toString().substring(0, 12)
                            : draft.id(),
                    draft.subject(), draft.title(), draft.source(), draft.conclusion(),
                    draft.evidence(), draft.missing(), draft.context(),
                    maxVersion + 1, Instant.now().toEpochMilli());
            all.add(saved);
            if (all.size() > MAX_ARTIFACTS) {
                all.sort(Comparator.comparingLong(Artifact::createdAt));
                all = new ArrayList<>(all.subList(all.size() - MAX_ARTIFACTS, all.size()));
            }
            save(userId, all);
            return saved;
        }
    }

    private void save(long userId, List<Artifact> artifacts) {
        Path file = fileFor(userId);
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(FILENAME + "." + System.nanoTime() + ".tmp");
            Files.writeString(tmp,
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .writeValueAsString(artifacts),
                    StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("research artifacts 写入失败: userId={} err={}", userId, e.toString());
            throw new IllegalStateException("研究快照保存失败: " + e.getMessage(), e);
        }
    }

    /** 某 subject 的版本序列（version 降序——最新在前）。 */
    public List<Artifact> bySubject(long userId, String subject) {
        return load(userId).stream()
                .filter(a -> a.subject().equals(subject))
                .sorted(Comparator.comparingInt(Artifact::version).reversed())
                .toList();
    }

    /**
     * 检索（助手 {@code search_research_artifacts} 工具消费，M12-P2.6）：
     * subject/title/conclusion 任一包含关键词（忽略大小写）即命中；两关键词
     * 同时给则取交集。createdAt 降序，limit 夹取 1..20（缺省 8）——工具面
     * 上下文预算有限，不给全量。
     */
    public List<Artifact> search(long userId, String subjectKeyword,
                                 String textKeyword, int limit) {
        String subj = subjectKeyword == null ? "" : subjectKeyword.trim().toLowerCase(java.util.Locale.ROOT);
        String text = textKeyword == null ? "" : textKeyword.trim().toLowerCase(java.util.Locale.ROOT);
        int capped = Math.max(1, Math.min(20, limit));
        return load(userId).stream()
                .filter(a -> subj.isEmpty()
                        || a.subject().toLowerCase(java.util.Locale.ROOT).contains(subj))
                .filter(a -> {
                    if (text.isEmpty()) {
                        return true;
                    }
                    String haystack = (a.title() + "\n" + a.conclusion())
                            .toLowerCase(java.util.Locale.ROOT);
                    return haystack.contains(text);
                })
                .sorted(Comparator.comparingLong(Artifact::createdAt).reversed())
                .limit(capped)
                .toList();
    }

    /** subject 分组摘要（列表页：最新版本号 + 条数 + 最近更新时间，倒序）。 */
    public List<Map<String, Object>> subjects(long userId) {
        Map<String, List<Artifact>> bySubject = new LinkedHashMap<>();
        for (Artifact a : load(userId)) {
            bySubject.computeIfAbsent(a.subject(), k -> new ArrayList<>()).add(a);
        }
        return bySubject.entrySet().stream()
                .map(e -> {
                    List<Artifact> versions = e.getValue();
                    Artifact latest = versions.stream()
                            .max(Comparator.comparingInt(Artifact::version)).orElseThrow();
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("subject", e.getKey());
                    row.put("count", versions.size());
                    row.put("latest_version", latest.version());
                    row.put("latest_title", latest.title());
                    row.put("latest_created_at", latest.createdAt());
                    return row;
                })
                .sorted(Comparator.comparingLong(r -> -(long) r.get("latest_created_at")))
                .toList();
    }

    /**
     * 某 subject 全史导出 markdown（VT「全史导出」语义）：版本倒序、结论 +
     * 证据列表 + 环境快照 + missing 如实——「什么变了」的原始物料。
     */
    public String exportMarkdown(long userId, String subject) {
        List<Artifact> versions = bySubject(userId, subject);
        StringBuilder sb = new StringBuilder();
        sb.append("# 研究档案 · ").append(subject).append("\n\n");
        sb.append("共 ").append(versions.size()).append(" 个版本 · 导出时间 ")
                .append(Instant.now().toString()).append("\n\n");
        for (Artifact a : versions) {
            sb.append("---\n\n## v").append(a.version()).append(" · ")
                    .append(a.title() == null || a.title().isBlank() ? "(无标题)" : a.title())
                    .append("\n\n");
            sb.append("- 来源：").append(a.source()).append("\n");
            sb.append("- 时间：").append(Instant.ofEpochMilli(a.createdAt())).append("\n");
            if (a.context() != null) {
                sb.append("- 环境：phase=").append(a.context().phase())
                        .append(" / state=").append(a.context().state())
                        .append(" / 自选 ").append(a.context().watchCount()).append(" 只")
                        .append(" / 数据日 ").append(a.context().asOfDate()).append("\n");
            }
            sb.append("\n### 结论\n\n").append(a.conclusion()).append("\n\n");
            sb.append("### 证据\n\n");
            if (a.evidence() == null || a.evidence().isEmpty()) {
                sb.append("（无证据条）\n\n");
            } else {
                for (Evidence ev : a.evidence()) {
                    sb.append("- `").append(ev.kind()).append("` ").append(ev.ref()).append("\n");
                }
                sb.append("\n");
            }
            sb.append("### 缺失证据\n\n");
            if (a.missing() == null || a.missing().isEmpty()) {
                sb.append("（无）\n\n");
            } else {
                for (String m : a.missing()) {
                    sb.append("- ").append(m).append("\n");
                }
                sb.append("\n");
            }
        }
        return sb.toString();
    }
}
