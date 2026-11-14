package com.cosine.stock.app.strategy;

import com.cosine.stock.domain.backtest.CustomSignalLookup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 自定义信号库读面（checkpoint §二十一）：csg_ 两步 id 解析（csg_X → X，
 * 兜底原样）、白名单校验 fail-closed（损坏/越界定义 → IllegalArgumentException，
 * registry.get 未知 id 同语义）、kind 缺省 entry。
 */
class CustomSignalLibraryTest {

    @TempDir
    Path dir;

    private CustomSignalLibrary library() {
        return new CustomSignalLibrary(dir.toString());
    }

    private Path userDir() throws Exception {
        return Files.createDirectories(dir.resolve("user_data").resolve("custom_signals").resolve("42"));
    }

    private static void writeSignal(Path dir, String id, Map<String, Object> payload) throws Exception {
        Files.writeString(dir.resolve(id + ".json"), new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsString(payload));
    }

    @Test
    void resolvesEntryIdStrippingPrefixThenFallback() throws Exception {
        Path ud = userDir();
        writeSignal(ud, "high", Map.of(
                "id", "high", "name", "高价", "kind", "entry", "enabled", true,
                "conditions", List.of(Map.of("left", "close", "op", ">", "right", "10.4"))));

        CustomSignalLookup.CustomSignal byStripped = library().find(42, "csg_high");
        assertThat(byStripped).isNotNull();
        assertThat(byStripped.id()).isEqualTo("high");
        assertThat(byStripped.kind()).isEqualTo("entry");
        assertThat(byStripped.entryEnabled()).isTrue();
        assertThat(byStripped.exitEnabled()).isFalse();
        assertThat(byStripped.definition().conditions()).hasSize(1);
        // 原样 id 直查（不带前缀引用）
        assertThat(library().find(42, "high")).isNotNull();
    }

    @Test
    void fallsBackToLiteralCsgPrefixedLibraryId() throws Exception {
        Path ud = userDir();
        writeSignal(ud, "csg_legacy", Map.of(
                "id", "csg_legacy", "name", "存量", "kind", "both",
                "conditions", List.of(Map.of("left", "close", "op", ">", "right", "5"))));
        CustomSignalLookup.CustomSignal signal = library().find(42, "csg_csg_legacy");
        assertThat(signal).isNotNull();
        assertThat(signal.exitEnabled()).isTrue();
        assertThat(signal.entryEnabled()).isTrue();
    }

    @Test
    void unknownOrMissingReturnsNullAndInvalidFailsClosed() throws Exception {
        Path ud = userDir();
        // 未登记 → null（调用方 fail-closed 报错）
        assertThat(library().find(42, "csg_absent")).isNull();
        // 白名单越界字段 → IllegalArgumentException（registry 未知 id 同语义）
        writeSignal(ud, "bad", Map.of(
                "id", "bad", "name", "坏", "kind", "entry",
                "conditions", List.of(Map.of("left", "ma20", "op", ">", "right", "1"))));
        assertThatThrownBy(() -> library().find(42, "csg_bad"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bad");
        // 损坏 JSON → fail-closed
        Files.writeString(ud.resolve("corrupt.json"), "{not-json");
        assertThatThrownBy(() -> library().find(42, "csg_corrupt"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("corrupt");
        // 缺 name/conditions → 校验闸门拒
        writeSignal(ud, "noname", Map.of("id", "noname", "kind", "entry"));
        assertThatThrownBy(() -> library().find(42, "csg_noname"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
