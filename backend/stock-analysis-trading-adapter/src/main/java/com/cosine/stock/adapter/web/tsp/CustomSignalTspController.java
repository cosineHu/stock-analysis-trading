package com.cosine.stock.adapter.web.tsp;

import com.alibaba.cola.exception.BizException;
import com.cosine.stock.app.strategy.SignalGenerateExe;
import com.cosine.stock.app.user.executor.UserContextResolver;
import com.cosine.stock.client.exception.SignalErrors;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 自定义信号（策略页 CustomSignalDialog 数据面，parity 清扫）。
 * 存储（用户体系 v2 隔离修正，用户反馈 2026-09-13）：{dataDir}/user_data/custom_signals/
 * {@code {userId}/{id}.json}——策略页自定义信号属用户级数据，原全局目录会让所有用户
 * 共享同一份信号集（与自选/监控规则同类的按用户边界）。历史全局目录为空、无需迁移。
 * 每信号一文件，契约体透传存取——形状演进由前端自治，但 {@code created_at} 与
 * {@code archived} 两类字段<b>由服务端裁决</b>（见 {@link #save}）：前者不允许漂移，
 * 后者不允许被缺省载荷静默翻转。options 为 enriched 列静态枚举；
 * AI 生成（/ai/generate）为声明式定义生成——LLM 产 {name,conditions} 过白名单校验回填表单，不落盘。
 */
@RestController
@RequestMapping("/api/custom-signals")
public class CustomSignalTspController {

    private static final Pattern VALID_ID = Pattern.compile("^[a-zA-Z0-9_-]+$");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path baseDir;
    private final UserContextResolver userContext;
    private final SignalGenerateExe signalGenerate;

    public CustomSignalTspController(@Value("${app.data.dir}") String dataDir,
                                     UserContextResolver userContext,
                                     SignalGenerateExe signalGenerate) {
        this.baseDir = Paths.get(dataDir, "user_data", "custom_signals");
        this.userContext = userContext;
        this.signalGenerate = signalGenerate;
    }

    /** 当前用户的信号目录（按 userId 隔离；目录按需创建）。 */
    private Path dir() {
        return baseDir.resolve(String.valueOf(userContext.currentUserId()));
    }

    @GetMapping
    public Map<String, Object> list() {
        List<Map<String, Object>> signals = new ArrayList<>();
        Path dir = dir();
        if (Files.isDirectory(dir)) {
            try (var stream = Files.list(dir)) {
                for (Path f : stream.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                    try {
                        signals.add(JSON.readValue(f.toFile(), Map.class));
                    } catch (IOException ignored) {
                        // 单文件损坏跳过，不阻断列表
                    }
                }
            } catch (IOException ignored) {
                // 目录缺失 = 空列表
            }
        }
        signals.sort(Comparator.comparing(
                (Map<String, Object> m) -> String.valueOf(m.getOrDefault("created_at", ""))).reversed());
        return Map.of("signals", signals);
    }

    /** GET /options：enriched 列静态枚举（数值列 + 操作符 + 触发种类）。 */
    @GetMapping("/options")
    public Map<String, Object> options() {
        List<Map<String, Object>> fields = new ArrayList<>();
        for (String[] f : new String[][]{
                {"close", "收盘价"}, {"change_pct", "涨跌幅"}, {"volume", "成交量"},
                {"amount", "成交额"}, {"turnover_rate", "换手率"},
                {"consecutive_limit_ups", "连板天数"}}) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", f[0]);
            m.put("label", f[1]);
            fields.add(m);
        }
        List<Map<String, Object>> kinds = new ArrayList<>();
        for (String[] k : new String[][]{{"price", "价格触发"}, {"volume", "量能触发"},
                {"indicator", "指标触发"}}) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", k[0]);
            m.put("label", k[1]);
            kinds.add(m);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fields", fields);
        body.put("operators", List.of(">", "<", ">=", "<=", "==", "cross_up", "cross_down"));
        body.put("kinds", kinds);
        body.put("maxDays", 60);
        return body;
    }

    /**
     * POST：保存（id 必填；契约体透传 + {@code created_at}/{@code archived} 治理）。
     *
     * <p>治理口径逐条对齐上游 {@code api/signals.py save_signal}——透传不等于全放行，
     * 两个字段必须由服务端裁决：
     * <ul>
     *   <li>{@code created_at}：新建补写，编辑时缺省则沿用盘上原值（<b>时间不能漂移</b>）。
     *       列表按 created_at 倒序，旧定义缺该字段会沉到最后。</li>
     *   <li>{@code archived}：请求体<b>未携带</b>（null）时保留盘上原值——{@code AddFactorSignalDialog}
     *       用固定 id（{@code f_{factor}}）做 upsert，纯透传会把已归档信号静默「复活」。
     *       显式携带则按携带值裁决；归档写 archived_at，恢复置 null。</li>
     * </ul>
     */
    @PostMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> signal) {
        String id = String.valueOf(signal.getOrDefault("id", ""));
        if (!VALID_ID.matcher(id).matches()) {
            throw SignalErrors.idInvalid();
        }
        Map<String, Object> existing = readExisting(id);
        boolean prevArchived = existing != null && Boolean.TRUE.equals(existing.get("archived"));
        Object requested = signal.get("archived");
        boolean archived = requested instanceof Boolean b ? b : prevArchived;
        signal.put("archived", archived);
        if (archived) {
            Object carried = nonBlank(signal.get("archived_at"));
            Object previous = existing == null ? null : nonBlank(existing.get("archived_at"));
            signal.put("archived_at", carried != null ? carried : previous != null ? previous : now());
        } else {
            signal.put("archived_at", null);
        }
        if (nonBlank(signal.get("created_at")) == null) {
            Object previous = existing == null ? null : nonBlank(existing.get("created_at"));
            signal.put("created_at", previous != null ? previous : now());
        }
        write(id, signal);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("signal", signal);
        return body;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        if (!VALID_ID.matcher(id).matches()) {
            throw SignalErrors.idInvalid();
        }
        try {
            Files.deleteIfExists(dir().resolve(id + ".json"));
        } catch (IOException e) {
            throw SignalErrors.saveFailed(e.getMessage());
        }
        return Map.of("ok", true);
    }

    /** POST /ai/generate：AI 信号生成（撤 SIGNAL-AI-001，STRATEGY-501 信号级真做）。 */
    @PostMapping("/ai/generate")
    public Map<String, Object> aiGenerate(@RequestBody(required = false) Map<String, Object> body) {
        String description = body == null || body.get("description") == null
                ? "" : String.valueOf(body.get("description"));
        return signalGenerate.generateSignal(description, null, null);
    }

    /**
     * 归档/恢复（上游 api/signals.py {@code _set_archived} 逐条语义）：可逆标记位，
     * 不影响编译注入——已引用该信号的策略/监控照常计算，归档只影响信号库/选择器
     * 可见性。归档写 {@code archived_at}，恢复置 null；{@code updated_at} 同步刷新。
     */
    @PostMapping("/{id}/archive")
    public Map<String, Object> archive(@PathVariable String id) {
        return setArchived(id, true);
    }

    @PostMapping("/{id}/unarchive")
    public Map<String, Object> unarchive(@PathVariable String id) {
        return setArchived(id, false);
    }

    private Map<String, Object> setArchived(String id, boolean archived) {
        if (!VALID_ID.matcher(id).matches()) {
            throw SignalErrors.idInvalid();
        }
        Map<String, Object> signal = readExisting(id);
        if (signal == null) {
            throw SignalErrors.notFound(id);
        }
        String now = now();
        signal.put("archived", archived);
        signal.put("archived_at", archived ? now : null);
        if (nonBlank(signal.get("created_at")) == null) {
            signal.put("created_at", now);   // 上游 _set_archived 同：旧定义补写创建时间
        }
        signal.put("updated_at", now);
        write(id, signal);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("signal", signal);
        return body;
    }

    /** 读盘上现有定义；文件缺失或损坏返回 null（保存路径据此判「新建 vs 编辑」）。 */
    private Map<String, Object> readExisting(String id) {
        Path file = dir().resolve(id + ".json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return new LinkedHashMap<>(JSON.readValue(file.toFile(), Map.class));
        } catch (IOException e) {
            return null;   // 损坏视同不存在，由本次保存覆盖重写
        }
    }

    /** 非空白字符串值；null / 空串当「未携带」（上游 {@code not sig.get(...)} 同口径）。 */
    private static Object nonBlank(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : value;
    }

    /**
     * 时间戳 = 本地时区、秒精度、无时区后缀（上游 {@code datetime.now().isoformat(timespec="seconds")}
     * 同口径）。<b>不是 Instant</b>：前端对 {@code created_at}/{@code archived_at} 做裸字符串
     * 切片展示（{@code slice(0,16).replace('T',' ')}），不做时区换算，带 Z 的 UTC 值会显示成
     * 8 小时前；列表排序亦按字符串字典序，秒精度保证同秒内可比。
     */
    private static String now() {
        return LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
    }

    private void write(String id, Map<String, Object> signal) {
        Path dir = dir();
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve(id + ".json." + System.nanoTime() + ".tmp");
            Files.writeString(tmp, JSON.writeValueAsString(signal));
            Files.move(tmp, dir.resolve(id + ".json"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw SignalErrors.saveFailed(e.getMessage());
        }
    }
}
