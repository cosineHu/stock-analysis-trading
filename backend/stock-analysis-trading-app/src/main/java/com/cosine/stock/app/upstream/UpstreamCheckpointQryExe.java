package com.cosine.stock.app.upstream;

import com.fasterxml.jackson.annotation.JsonProperty;

import com.cosine.stock.infrastructure.upstream.PortTraceReader;
import com.cosine.stock.infrastructure.upstream.UpstreamLockReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * 上游 checkpoint 聚合查询（票 M7-01，spec Q1/Q2/Q4/Q6）：lock 面 × 只读 git
 * drift → 可视化契约。状态判定语义对齐 {@code scripts/upstream-sync} Tier A/B：
 * <ul>
 *   <li>有 branch（cola）：分支 HEAD 前缀匹配 pinned → synced；</li>
 *   <li>semver+tag（agentscope）：最新 tag == version → synced（否则 behind，
 *       latest_tag 随面返回）；</li>
 *   <li>其余（tsp subtree/financial-api/sidecars）：HEAD 前缀匹配 pinned；</li>
 *   <li>tsp 额外 behind_count（rev-list --count 消费已 fetch 的 tsp/main，
 *       失败为 null——提示跑 {@code scripts/upstream-sync --fetch}）；</li>
 *   <li>head 取不到（离线/超时）→ unknown。</li>
 * </ul>
 *
 * <p>降级（spec Q3/Q6）：单上游 git 失败只降该家 unknown；全部 unknown 或 lock
 * 缺失 → {@code degraded=true + note}。TTL 缓存（in-memory，spec Q4）+
 * {@link #refresh()} 强失效；文件每轮现读（reader 侧无缓存），refresh 后立即生效。
 */
@Component
public class UpstreamCheckpointQryExe {

    private static final Logger log = LoggerFactory.getLogger(UpstreamCheckpointQryExe.class);

    private final UpstreamLockReader lockReader;
    private final PortTraceReader traceReader;
    private final GitRunner git;
    private final long cacheTtlMillis;

    private volatile CacheLine cache;

    @Autowired
    public UpstreamCheckpointQryExe(UpstreamLockReader lockReader, PortTraceReader traceReader,
                                    GitRunner git,
                                    @Value("${app.upstream.cache-ttl-seconds:600}") long cacheTtlSeconds) {
        this.lockReader = lockReader;
        this.traceReader = traceReader;
        this.git = git;
        this.cacheTtlMillis = cacheTtlSeconds * 1000L;
    }

    /**
     * 单上游可视化行（spec 冻结契约 Source 键序）。snake_case 键（upstream_head/
     * latest_tag/behind_count）经 {@code @JsonProperty} 显式映射——Jackson3 按
     * accessor 名序列化 record，不加注解会输出 camelCase 偏离契约。
     */
    public record SourceView(String name, String tier, String repo, String pinned, String version,
                             List<String> integration, String cadence,
                             @JsonProperty("upstream_head") String upstreamHead,
                             @JsonProperty("latest_tag") String latestTag, String state,
                             @JsonProperty("behind_count") Integer behindCount, String advice) {
    }

    /** trace 静态面行（契约 Trace 键序；baseline 12 位短 hash）。 */
    public record TraceView(@JsonProperty("java_class") String javaClass,
                            String repo, String baseline, String status,
                            String milestone, String paths, String notes) {
    }

    /** 聚合面（契约顶层）。 */
    public record CheckpointsView(String generatedAt, boolean degraded, String note,
                                  List<SourceView> sources, List<TraceView> traces) {
    }

    /** TTL 内命中缓存；否则现算。 */
    public CheckpointsView get() {
        CacheLine line = cache;
        if (line != null && System.currentTimeMillis() - line.builtAt < cacheTtlMillis) {
            return line.view;
        }
        return buildAndCache();
    }

    /** 强失效重建（POST /refresh）。 */
    public CheckpointsView refresh() {
        return buildAndCache();
    }

    private synchronized CheckpointsView buildAndCache() {
        CheckpointsView view = build();
        cache = new CacheLine(view, System.currentTimeMillis());
        return view;
    }

    private CheckpointsView build() {
        List<UpstreamLockReader.LockEntry> entries = lockReader.read();
        List<SourceView> sources = new java.util.ArrayList<>();
        for (UpstreamLockReader.LockEntry e : entries) {
            sources.add(assess(e));
        }
        boolean degraded = entries.isEmpty()
                || sources.stream().allMatch(s -> "unknown".equals(s.state()));
        String note;
        if (entries.isEmpty()) {
            note = "上游 lock 不可读（" + lockReader.file() + "），无法展示 checkpoint 面";
        } else if (degraded) {
            note = "上游 drift 状态不可获取（git 离线或超时）——可在本机执行 scripts/upstream-sync --fetch 后刷新";
        } else {
            note = null;
        }
        List<TraceView> traces = traceReader.read().stream()
                .map(t -> new TraceView(t.javaClass(), t.repo(), short12(t.baselineCommit()),
                        t.status(), t.milestone(), t.path(), t.notes()))
                .toList();
        log.info("upstream checkpoints built: sources={} degraded={}", sources.size(), degraded);
        return new CheckpointsView(Instant.now().toString(), degraded, note,
                List.copyOf(sources), List.copyOf(traces));
    }

    /** 单上游状态判定（语义沿 scripts/upstream-sync tier_a_lines/tier_b_line）。 */
    private SourceView assess(UpstreamLockReader.LockEntry e) {
        String pinned = firstNonBlank(e.pinnedCommit(), e.tagCommit(), e.version());
        String advice = adviceOf(e);
        String head = null;
        String latestTag = null;
        if (e.branch() != null && !e.branch().isBlank()) {
            head = git.run(List.of("ls-remote", e.repo(), e.branch()));
        } else if (isSemverTagged(e)) {
            latestTag = latestTag(e.repo());
        } else {
            head = git.run(List.of("ls-remote", e.repo(), "HEAD"));
        }
        Integer behindCount = null;
        if ("tick-stock-panel".equals(e.name()) && e.pinnedCommit() != null) {
            String count = git.run(List.of("rev-list", "--count",
                    e.pinnedCommit() + "..tsp/main"));
            behindCount = parseIntOrNull(count);
        }
        String state = "unknown";
        if (isSemverTagged(e)) {
            if (latestTag != null && latestTag.equals(e.version())) {
                state = "synced";
            } else if (latestTag != null) {
                state = "behind";
            }
        } else if (head != null && pinned != null
                && head.startsWith(pinned.substring(0, Math.min(12, pinned.length())))) {
            state = "synced";
        } else if (head != null) {
            state = "behind";
        }
        return new SourceView(e.name(), e.tier(), e.repo(), pinned, e.version(),
                e.integration(), e.cadence(), head, latestTag, state, behindCount, advice);
    }

    /** agentscope 形态：semver version + tag_commit（BOM 锁定）。 */
    private static boolean isSemverTagged(UpstreamLockReader.LockEntry e) {
        return e.version() != null && e.version().matches("\\d+\\..*")
                && e.tagCommit() != null
                && (e.pinnedCommit() == null || e.pinnedCommit().equals(e.tagCommit()));
    }

    /** ls-remote --tags --refs 剥 v 前缀后 semver 取最大；失败 null。 */
    private String latestTag(String repo) {
        String out = git.run(List.of("ls-remote", "--tags", "--refs", repo));
        if (out == null || out.isBlank()) {
            return null;
        }
        String best = null;
        int[] bestVer = null;
        for (String line : out.split("\n")) {
            int idx = line.indexOf("refs/tags/");
            if (idx < 0) {
                continue;
            }
            String name = line.substring(idx + "refs/tags/".length()).trim();
            String norm = stripV(name);
            int[] ver = parseSemver(norm);
            if (ver == null) {
                continue;
            }
            if (bestVer == null || compareVer(ver, bestVer) > 0) {
                bestVer = ver;
                best = norm;
            }
        }
        return best;
    }

    private static String stripV(String tag) {
        return tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
    }

    private static int[] parseSemver(String tag) {
        String[] parts = tag.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            int j = 0;
            while (j < p.length() && Character.isDigit(p.charAt(j))) {
                j++;
            }
            if (j == 0) {
                return null;   // 非纯数字前缀段（如 2.0.2-rc1）不参与比较
            }
            try {
                out[i] = Integer.parseInt(p.substring(0, j));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    private static int compareVer(int[] a, int[] b) {
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    private static String adviceOf(UpstreamLockReader.LockEntry e) {
        if ("tick-stock-panel".equals(e.name())) {
            return "subtree pull 后跑 vendored 前端 tsc";
        }
        if ("financial-api".equals(e.name())) {
            return "刷新 docs 契约快照并核对 FuyaoClient 条目";
        }
        if (isSemverTagged(e)) {
            return "更新 BOM 后跑 /ai/ping 冒烟";
        }
        if (e.branch() != null && !e.branch().isBlank()) {
            return "重 install 组件并跑编译+上下文冒烟";
        }
        return "评估 pinned_commit 之后的变更后升级镜像";
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static String short12(String commit) {
        return commit == null ? null : commit.substring(0, Math.min(12, commit.length()));
    }

    private static Integer parseIntOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record CacheLine(CheckpointsView view, long builtAt) {
    }
}
