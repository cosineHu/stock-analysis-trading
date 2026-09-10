package com.cosine.stock.infrastructure.upstream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * docs/upstream/upstream-lock.yaml（ADR-0002 Tier A 制品锁定）只读解析：
 * sidecars + frameworks → {@link LockEntry} 列表（覆盖 lock.yaml 全部 6 上游）。
 * 纯文件读取面——不触 git、不做网络；drift 状态判定归 app 层
 * （UpstreamCheckpointQryExe，语义对齐 scripts/upstream-sync Tier A）。
 *
 * <p>降级语义（M7 spec Q3）：文件缺失<b>或解析失败</b> → 空列表（不抛），
 * 由 app 层据此把整面降级为 {@code degraded=true + note}（纯只读查询面，
 * 无 4xx 语义）。YAML 解析复用 infrastructure 既有 snakeyaml 依赖
 * （TickFlowTiers 同款，不新增依赖）；目录来自 {@code app.upstream.docs-dir}
 * （缺省 {@code ../docs/upstream}：后端 dev cwd=backend/）。
 */
@Component
public class UpstreamLockReader {

    /** lock 文件名（docs/upstream/ 下，与 scripts/upstream-sync 同源）。 */
    public static final String FILE_NAME = "upstream-lock.yaml";

    private final Path docsDir;

    @Autowired
    public UpstreamLockReader(@Value("${app.upstream.docs-dir:../docs/upstream}") String docsDir) {
        this(Path.of(docsDir));
    }

    /** 测试直注形态（不经 Spring 属性解析）。 */
    public UpstreamLockReader(Path docsDir) {
        this.docsDir = docsDir;
    }

    /**
     * lock 条目：sidecar 与 framework 统一承载（tier 区分）。
     * sidecar 只有 repo/pinned_commit/integration(/note)；framework 视上游而异：
     * tsp=pinned_commit、agentscope=version+tag_commit、cola=version+branch+pinned_commit、
     * financial-api=version+pinned_commit——缺席字段为 null。
     */
    public record LockEntry(String name, String tier, String repo, String pinnedCommit,
                            String version, String tagCommit, String branch,
                            List<String> integration, String cadence, String note) {
    }

    /** lock 文件路径（degraded note 展示用）。 */
    public Path file() {
        return docsDir.resolve(FILE_NAME);
    }

    /** 文件是否可读（区分「缺失→degraded」与「存在但空」）。 */
    public boolean exists() {
        return Files.isReadable(file());
    }

    /** 解析全部条目（sidecars 在前、frameworks 在后，YAML 声明序）；缺失/失败 → 空列表。 */
    public List<LockEntry> read() {
        if (!exists()) {
            return List.of();
        }
        try (InputStream in = Files.newInputStream(file())) {
            Map<String, Object> root = new Yaml().load(in);
            List<LockEntry> entries = new ArrayList<>();
            collect(root, "sidecars", "sidecar", entries);
            collect(root, "frameworks", "framework", entries);
            return List.copyOf(entries);
        } catch (Exception e) {
            // 解析失败同缺失：只读面优雅降级，不向查询侧抛错
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static void collect(Map<String, Object> root, String section, String tier,
                                List<LockEntry> out) {
        if (!(root.get(section) instanceof Map<?, ?> sectionMap)) {
            return;
        }
        for (Map.Entry<?, ?> e : sectionMap.entrySet()) {
            if (!(e.getValue() instanceof Map)) {
                continue;
            }
            Map<String, Object> m = (Map<String, Object>) e.getValue();
            out.add(new LockEntry(
                    String.valueOf(e.getKey()), tier,
                    str(m.get("repo")),
                    str(m.get("pinned_commit")),
                    str(m.get("version")),
                    str(m.get("tag_commit")),
                    str(m.get("branch")),
                    strings(m.get("integration")),
                    str(m.get("cadence")),
                    str(m.get("note"))));
        }
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static List<String> strings(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                out.add(String.valueOf(item));
            }
        }
        return List.copyOf(out);
    }
}
