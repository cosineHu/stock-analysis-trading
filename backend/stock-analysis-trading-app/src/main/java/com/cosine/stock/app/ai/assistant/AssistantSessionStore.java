package com.cosine.stock.app.ai.assistant;

import com.cosine.stock.infrastructure.config.DataProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 助手会话历史服务端存储（TSP {@code app/custom/assistant/sessions.py} 对偶）。
 *
 * <p>动机：会话是用户产生的内容而非设备习惯，只存 localStorage 换设备即不可见。
 * 文件 {@code {data.dir}/user_data/assistant_sessions.json}，按用户隔离到子目录。
 *
 * <p><b>命名口径——与 {@link AssistantEvents} 相反</b>：本端点载荷是
 * <b>camelCase</b>（{@code activeId} / {@code createdAt} / {@code callId}），因为前端
 * {@code store.ts} 的会话结构与 localStorage 同形。PUT 只认 {@code activeId}——
 * 若按 snake {@code active_id} 读，活跃会话会静默丢失（不报错、只是选不中）。
 *
 * <p>容量纪律与前端一致：≤{@value #MAX_SESSIONS} 会话 × 每会话
 * ≤{@value #MAX_MESSAGES_PER_SESSION} 条消息，超限裁尾。消息内部形状由前端定义，
 * 后端只做「条数裁剪 + 元素粗检」，不解读字段（形状演进由前端自治）。
 */
@Component
public class AssistantSessionStore {

    private static final Logger log = LoggerFactory.getLogger(AssistantSessionStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final int MAX_SESSIONS = 20;
    public static final int MAX_MESSAGES_PER_SESSION = 200;
    private static final String FILENAME = "assistant_sessions.json";

    private final Path baseDir;

    public AssistantSessionStore(DataProperties dataProperties) {
        this.baseDir = Path.of(dataProperties.getDir(), "user_data", "assistant");
    }

    /** 当前用户的会话文件（按 userId 隔离，与自选/信号同类的用户数据边界）。 */
    Path fileFor(long userId) {
        return baseDir.resolve(String.valueOf(userId)).resolve(FILENAME);
    }

    /**
     * 读取 {@code {sessions, activeId}}；文件不存在/损坏返回空结构（不抛错——
     * 历史读不出来不该让助手打不开）。
     */
    public Map<String, Object> load(long userId) {
        Path file = fileFor(userId);
        if (!Files.isRegularFile(file)) {
            return empty();
        }
        try {
            return sanitize(JSON.readValue(file.toFile(), Map.class));
        } catch (IOException e) {
            log.warn("assistant sessions 文件损坏, 视为空: userId={} err={}", userId, e.toString());
            return empty();
        }
    }

    /**
     * 校验 + 裁剪 + 原子写；返回保留的会话数。
     *
     * <p>原子写（临时文件 + move）避免并发 PUT 交叉写出半截 JSON——前端防抖 1.5s
     * 且失败静默，半截文件会让下次启动读不出任何历史。
     */
    public int save(long userId, Map<String, Object> payload) {
        Map<String, Object> doc = sanitize(payload);
        Path file = fileFor(userId);
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(FILENAME + "." + System.nanoTime() + ".tmp");
            Files.writeString(tmp, JSON.writeValueAsString(doc));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("assistant sessions 写入失败: userId={} err={}", userId, e.toString());
            throw new IllegalStateException("会话保存失败: " + e.getMessage(), e);
        }
        @SuppressWarnings("unchecked")
        List<Object> sessions = (List<Object>) doc.get("sessions");
        return sessions.size();
    }

    /**
     * 结构校验 + 容量裁剪。只信「有非空字符串 id」的会话；消息非数组按空处理；
     * 消息裁尾至 200 条（保留最近的），会话裁尾至 20 个。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> sanitize(Map<?, ?> data) {
        List<Object> out = new ArrayList<>();
        if (data != null) {
            Object raw = data.get("sessions");
            if (raw instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> session)) {
                        continue;
                    }
                    Object id = session.get("id");
                    if (!(id instanceof String idText) || idText.isBlank()) {
                        continue;
                    }
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) session);
                    List<?> messages = session.get("messages") instanceof List<?> list2 ? list2 : List.of();
                    int from = Math.max(0, messages.size() - MAX_MESSAGES_PER_SESSION);
                    copy.put("messages", new ArrayList<>(messages.subList(from, messages.size())));
                    out.add(copy);
                }
            }
        }
        if (out.size() > MAX_SESSIONS) {
            out = new ArrayList<>(out.subList(0, MAX_SESSIONS));
        }
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("sessions", out);
        doc.put("activeId", activeId(data));
        return doc;
    }

    /** {@code activeId} 只认字符串；缺失/非法 → 空串（前端据此回退到首会话）。 */
    static String activeId(Map<?, ?> data) {
        if (data != null && data.get("activeId") instanceof String active) {
            return active;
        }
        return "";
    }

    private static Map<String, Object> empty() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("sessions", List.of());
        doc.put("activeId", "");
        return doc;
    }
}
