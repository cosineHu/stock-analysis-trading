package com.cosine.stock.app.strategy;

import com.cosine.stock.domain.backtest.CustomSignalLookup;
import com.cosine.stock.domain.signal.SignalAiDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自定义信号库读面（checkpoint §二十一：csg_ 求值面物化的 app 侧解析缝实现）：
 * 信号库 JSON（{data.dir}/user_data/custom_signals/{userId}/{id}.json，
 * CustomSignalTspController 同布局）→ 白名单校验后的领域定义。
 * 常规写面留在控制器（落盘即生效语义）；本类写面仅限 ai/iterate 草稿落盘
 * （checkpoint §二十三，{@link #saveDraft}——上游 research_only 纪律：
 * enabled=false 不自动上线，启用由人拍板），供回测 entry 引用消费。
 *
 * <p>引用 id 规则（SignalMaskBuilder 列名规则同源）：回测 entry 写
 * {@code csg_{信号id}} → 信号库 id = {信号id}；库内 id 自带 {@code csg_}
 * 前缀的存量定义按原样二次解析（两步容错）。定义损坏/校验不过 →
 * IllegalArgumentException fail-closed（registry.get 未知 id 同语义——
 * 不静默跳过，宁报错不出空信号）。
 */
@Component
public class CustomSignalLibrary {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ENTRY_PREFIX = "csg_";

    private final Path baseDir;

    public CustomSignalLibrary(@Value("${app.data.dir}") String dataDir) {
        this.baseDir = Paths.get(dataDir, "user_data", "custom_signals");
    }

    /** 草稿 id 是否已占用（ai/iterate 草稿 id 分配循环，上游 engine.has 同语义）。 */
    public boolean exists(long userId, String id) {
        return Files.isRegularFile(baseDir.resolve(String.valueOf(userId)).resolve(id + ".json"));
    }

    /**
     * AI 迭代草稿落盘（checkpoint §二十三，上游 {@code _save_draft} 适配）：
     * {@code enabled=false} + {@code research_only=true}——不自动上线，回测
     * 验证与启用由人拍板（上游 #255 发布闸纪律）。契约体与控制器 save 面
     * 同形状（id/kind/conditions/enabled/archived/created_at）；name 取定义
     * 自身的信号名（迭代轮次演进一致——模型改名即草稿改名）；覆盖写沿用
     * 盘上 {@code created_at}（编辑不漂移，控制器治理口径同源）。
     */
    public void saveDraft(long userId, String id,
                          SignalAiDefinition.Definition definition, String description) {
        Path file = baseDir.resolve(String.valueOf(userId)).resolve(id + ".json");
        Map<String, Object> signal = new LinkedHashMap<>();
        signal.put("id", id);
        signal.put("name", definition.name());
        signal.put("kind", "entry");
        signal.put("conditions", definition.conditionsAsMaps());
        signal.put("enabled", false);
        signal.put("archived", false);
        signal.put("archived_at", null);
        signal.put("created_at", existingCreatedAt(file));
        signal.put("research_only", true);
        signal.put("source", "ai_iterate");
        if (description != null && !description.isBlank()) {
            signal.put("description", description.strip());
        }
        try {
            Files.createDirectories(file.getParent());
            JSON.writeValue(file.toFile(), signal);
        } catch (IOException e) {
            throw new IllegalStateException("AI 迭代草稿落盘失败: " + id + ": " + e.getMessage(), e);
        }
    }

    /** 覆盖写沿用盘上 created_at；读不到/损坏 → 当前时刻（新草稿）。 */
    private String existingCreatedAt(Path file) {
        if (Files.isRegularFile(file)) {
            try {
                Map<String, Object> raw = JSON.readValue(file.toFile(), Map.class);
                Object createdAt = raw.get("created_at");
                if (createdAt != null && !String.valueOf(createdAt).isBlank()) {
                    return String.valueOf(createdAt);
                }
            } catch (IOException | RuntimeException ignored) {
                // 损坏草稿覆盖写按新草稿计时
            }
        }
        return LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    /** 信号库清单头（监控 options 选项面消费；损坏档跳过不放大）。 */
    public record SignalHead(String id, String name, boolean enabled) {
    }

    /**
     * 当前用户信号库清单头（checkpoint §二十六，上游 load_csg 选项面同源）：
     * {@code enabled != false} 过滤由调用方做（本方法返回全量含禁用——上游
     * 选项面 {@code cs.get("enabled") is not False} 同口径的单点在消费侧）。
     * id 升序；损坏/缺 id 档跳过。
     */
    public List<SignalHead> listHeads(long userId) {
        Path dir = baseDir.resolve(String.valueOf(userId));
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<SignalHead> out = new ArrayList<>();
        try (var files = Files.newDirectoryStream(dir, "*.json")) {
            for (Path file : files) {
                try {
                    Map<String, Object> raw = JSON.readValue(file.toFile(), Map.class);
                    Object id = raw.get("id");
                    if (id == null) {
                        continue;
                    }
                    out.add(new SignalHead(String.valueOf(id),
                            String.valueOf(raw.getOrDefault("name", id)),
                            !Boolean.FALSE.equals(raw.get("enabled"))));
                } catch (IOException | RuntimeException ignored) {
                    // 单档损坏跳过（list 同语义，不阻断选项面）
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        out.sort(Comparator.comparing(SignalHead::id));
        return List.copyOf(out);
    }

    /** 回测 entry 引用解析：两步 id 解析 + 白名单校验；未登记 → null（调用方报错）。
     * M142 前口径（白名单不含扩展列）——保留给无扩展面调用方。 */
    public CustomSignalLookup.CustomSignal find(long userId, String entryId) {
        return find(userId, entryId, java.util.Set.of());
    }

    /**
     * 同上（M142 csg_ 白名单扩展）：{@code extColumns} = 本站可评估扩展列
     * （{@code ExtEvaluationContext.availableColumns()}）——定义从 this 可引用
     * 扩展时序列（当日截面标量比较；cross/days&gt;0 校验器 loud 拒）。
     * <b>求值面与校验域同扩</b>（M140「校验域=求值域」裁决的翻面条件成立）：
     * 回测经 {@code StrategyBacktestRequest.extLookup} 缝、监控 truth 闭包经
     * extContext 截面——两个消费面都已接线，扩白名单才不产生静默死条件。
     */
    public CustomSignalLookup.CustomSignal find(long userId, String entryId,
                                                java.util.Set<String> extColumns) {
        String id = entryId.startsWith(ENTRY_PREFIX)
                ? entryId.substring(ENTRY_PREFIX.length()) : entryId;
        CustomSignalLookup.CustomSignal signal = read(userId, id, extColumns);
        if (signal == null && !id.equals(entryId)) {
            signal = read(userId, entryId, extColumns);   // 库内 id 自带 csg_ 前缀的存量
        }
        return signal;
    }

    private CustomSignalLookup.CustomSignal read(long userId, String id,
                                                 java.util.Set<String> extColumns) {
        Path file = baseDir.resolve(String.valueOf(userId)).resolve(id + ".json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            Map<String, Object> raw = JSON.readValue(file.toFile(), Map.class);
            // name/conditions 白名单校验（kind/enabled 等库内治理字段不参与定义）
            SignalAiDefinition.Definition definition =
                    SignalAiDefinition.parseAndValidate(raw, extColumns);
            String kind = String.valueOf(raw.getOrDefault("kind", "entry"));
            return new CustomSignalLookup.CustomSignal(id, kind, definition);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "custom signal definition invalid: " + id + ": " + e.getMessage(), e);
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "custom signal definition unreadable: " + id + ": " + e.getMessage(), e);
        }
    }
}
