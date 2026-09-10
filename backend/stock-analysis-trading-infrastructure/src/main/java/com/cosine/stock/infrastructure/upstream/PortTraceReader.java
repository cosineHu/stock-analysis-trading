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
 * docs/upstream/port-trace.yaml（ADR-0002 Tier C 移植追溯）只读解析：
 * traces → {@link TraceEntry} 列表。M7 spec Q2 决议：web 端只做<b>静态面</b>
 * （条目 + status/milestone），live diff（P0/P1/P2 分级）fetch 侵入工作树、
 * 留独立小票——本类不触 git，实时分级指引前端提示跑
 * {@code python scripts/upstream-sync --fetch}。
 *
 * <p>降级语义（M7 spec Q3）：文件缺失/解析失败 → 空列表（不抛），由 app 层
 * 整面降级 degraded=true + note。YAML 解析复用既有 snakeyaml（不新增依赖）；
 * 目录来自 {@code app.upstream.docs-dir}（缺省 {@code ../docs/upstream}）。
 */
@Component
public class PortTraceReader {

    /** trace 文件名（docs/upstream/ 下，与 scripts/upstream-sync 同源）。 */
    public static final String FILE_NAME = "port-trace.yaml";

    private final Path docsDir;

    @Autowired
    public PortTraceReader(@Value("${app.upstream.docs-dir:../docs/upstream}") String docsDir) {
        this(Path.of(docsDir));
    }

    /** 测试直注形态（不经 Spring 属性解析）。 */
    public PortTraceReader(Path docsDir) {
        this.docsDir = docsDir;
    }

    /**
     * trace 条目静态面：repo 取 upstream.repo、path 取 upstream.path，
     * 其余逐字段透传（notes 为 YAML 折叠标量，snakeyaml 已折为单行）。
     */
    public record TraceEntry(String javaClass, String repo, String baselineCommit,
                             String status, String milestone, String path, String notes) {
    }

    /** trace 文件路径（degraded note 展示用）。 */
    public Path file() {
        return docsDir.resolve(FILE_NAME);
    }

    /** 文件是否可读（区分「缺失→degraded」与「存在但无条目」）。 */
    public boolean exists() {
        return Files.isReadable(file());
    }

    /** 解析全部 trace 条目（YAML 声明序）；缺失/失败 → 空列表。 */
    public List<TraceEntry> read() {
        if (!exists()) {
            return List.of();
        }
        try (InputStream in = Files.newInputStream(file())) {
            Map<String, Object> root = new Yaml().load(in);
            List<TraceEntry> entries = new ArrayList<>();
            if (root.get("traces") instanceof List<?> traces) {
                for (Object item : traces) {
                    if (item instanceof Map<?, ?> raw) {
                        entries.add(toEntry(raw));
                    }
                }
            }
            return List.copyOf(entries);
        } catch (Exception e) {
            // 解析失败同缺失：只读面优雅降级
            return List.of();
        }
    }

    private static TraceEntry toEntry(Map<?, ?> raw) {
        Object upstream = raw.get("upstream");
        Map<?, ?> up = upstream instanceof Map<?, ?> m ? m : Map.of();
        return new TraceEntry(
                str(raw.get("java_class")),
                str(up.get("repo")),
                str(raw.get("baseline_commit")),
                str(raw.get("status")),
                str(raw.get("milestone")),
                str(up.get("path")),
                str(raw.get("notes")));
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }
}
