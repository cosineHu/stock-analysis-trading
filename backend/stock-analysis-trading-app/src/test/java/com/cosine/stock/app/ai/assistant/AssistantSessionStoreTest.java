package com.cosine.stock.app.ai.assistant;

import com.cosine.stock.infrastructure.config.DataProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话历史存取（TSP {@code sessions.py} 对偶）。
 *
 * <p>回归意义：{@code activeId} 是 <b>camelCase</b>——按 snake 读写会静默丢失活跃会话
 * （不报错，只是用户下次打开助手选不中上次那个会话）。另锁容量裁剪与损坏文件降级。
 */
final class AssistantSessionStoreTest {

    @TempDir
    Path dataDir;

    private AssistantSessionStore store() {
        DataProperties props = new DataProperties();
        props.setDir(dataDir.toString());
        return new AssistantSessionStore(props);
    }

    private static Map<String, Object> payload(List<Object> sessions, String activeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessions", sessions);
        body.put("activeId", activeId);
        return body;
    }

    private static Map<String, Object> session(String id, int messageCount) {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("id", id);
        session.put("title", "会话 " + id);
        session.put("createdAt", 1730000000000L);
        List<Object> messages = new ArrayList<>();
        for (int i = 0; i < messageCount; i++) {
            messages.add(Map.of("id", "m" + i, "role", "user", "content", "问 " + i, "ts", 1));
        }
        session.put("messages", messages);
        return session;
    }

    @Test
    void roundTripKeepsActiveIdCamelCase() {
        AssistantSessionStore store = store();
        int kept = store.save(7L, payload(List.of(session("s1", 2), session("s2", 1)), "s2"));
        assertThat(kept).isEqualTo(2);

        Map<String, Object> loaded = store.load(7L);
        assertThat(loaded).as("activeId 必须是 camelCase 同样返回").containsKey("activeId");
        assertThat(loaded).doesNotContainKey("active_id");
        assertThat(loaded.get("activeId")).isEqualTo("s2");
        assertThat((List<?>) loaded.get("sessions")).hasSize(2);
    }

    @Test
    void missingFileReturnsEmptyShape() {
        Map<String, Object> loaded = store().load(42L);
        assertThat((List<?>) loaded.get("sessions")).isEmpty();
        assertThat(loaded.get("activeId")).isEqualTo("");
    }

    @Test
    void corruptFileDegradesToEmpty() throws Exception {
        AssistantSessionStore store = store();
        Path file = store.fileFor(1L);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{ 这不是 JSON");
        Map<String, Object> loaded = store.load(1L);
        assertThat((List<?>) loaded.get("sessions")).isEmpty();
    }

    @Test
    void sessionsCappedAtTwentyKeepingFirst() {
        List<Object> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            many.add(session("s" + i, 1));
        }
        AssistantSessionStore store = store();
        assertThat(store.save(1L, payload(many, "s0"))).isEqualTo(AssistantSessionStore.MAX_SESSIONS);
        List<?> kept = (List<?>) store.load(1L).get("sessions");
        assertThat(kept).hasSize(20);
        assertThat(((Map<?, ?>) kept.get(0)).get("id")).as("裁尾保留前 20").isEqualTo("s0");
    }

    @Test
    void messagesTrimmedKeepingLatest() {
        AssistantSessionStore store = store();
        store.save(1L, payload(List.of(session("s1", 250)), "s1"));
        Map<?, ?> loaded = (Map<?, ?>) ((List<?>) store.load(1L).get("sessions")).get(0);
        List<?> messages = (List<?>) loaded.get("messages");
        assertThat(messages).hasSize(AssistantSessionStore.MAX_MESSAGES_PER_SESSION);
        assertThat(((Map<?, ?>) messages.get(messages.size() - 1)).get("id"))
                .as("裁尾 = 保留最近消息").isEqualTo("m249");
        assertThat(((Map<?, ?>) messages.get(0)).get("id")).isEqualTo("m50");
    }

    @Test
    void sessionsWithoutStringIdAreDropped() {
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("title", "无 id");
        bad.put("messages", List.of());
        Map<String, Object> alsoBad = new LinkedHashMap<>();
        alsoBad.put("id", "");
        alsoBad.put("messages", List.of());
        AssistantSessionStore store = store();
        store.save(1L, payload(List.of(bad, alsoBad, session("ok", 1)), "ok"));
        List<?> kept = (List<?>) store.load(1L).get("sessions");
        assertThat(kept).hasSize(1);
        assertThat(((Map<?, ?>) kept.get(0)).get("id")).isEqualTo("ok");
    }

    @Test
    void nonStringActiveIdBecomesEmpty() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessions", List.of());
        body.put("activeId", 123);
        AssistantSessionStore store = store();
        store.save(1L, body);
        assertThat(store.load(1L).get("activeId")).isEqualTo("");
    }

    @Test
    void usersAreIsolated() {
        AssistantSessionStore store = store();
        store.save(1L, payload(List.of(session("a", 1)), "a"));
        store.save(2L, payload(List.of(session("b", 1)), "b"));
        assertThat(((Map<?, ?>) ((List<?>) store.load(1L).get("sessions")).get(0)).get("id")).isEqualTo("a");
        assertThat(store.load(2L).get("activeId")).isEqualTo("b");
    }

    @Test
    void messagesMissingBecomesEmptyList() {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("id", "s1");
        session.put("title", "无消息");
        AssistantSessionStore store = store();
        store.save(1L, payload(List.of(session), "s1"));
        Map<?, ?> loaded = (Map<?, ?>) ((List<?>) store.load(1L).get("sessions")).get(0);
        assertThat((List<?>) loaded.get("messages")).isEmpty();
    }
}
