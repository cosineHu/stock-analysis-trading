package com.cosine.stock.app.strategy;

import com.cosine.stock.domain.backtest.CustomSignalLookup;
import com.cosine.stock.domain.signal.SignalAiDefinition;
import com.fasterxml.jackson.databind.ObjectMapper;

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

    private static final ObjectMapper JSON = new ObjectMapper();

    private static void writeSignal(Path dir, String id, Map<String, Object> payload) throws Exception {
        Files.writeString(dir.resolve(id + ".json"), JSON.writeValueAsString(payload));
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

    @Test
    void saveDraftWritesResearchOnlyShapeAndFindConsumesIt() throws Exception {
        // checkpoint §二十三：草稿写面——enabled=false + research_only=true
        // 不自动上线，启用由人拍板；落盘即被 find（csg_ 求值面）消费
        CustomSignalLibrary library = library();
        SignalAiDefinition.Definition definition = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "放量上涨",
                "conditions", List.of(Map.of("left", "change_pct", "op", ">", "right", "3"))));
        assertThat(library.exists(42, "ai_ab12cd34")).isFalse();

        library.saveDraft(42, "ai_ab12cd34", definition, "涨跌幅大于3%");

        assertThat(library.exists(42, "ai_ab12cd34")).isTrue();
        Path file = dir.resolve("user_data").resolve("custom_signals")
                .resolve("42").resolve("ai_ab12cd34.json");
        Map<String, Object> draft = JSON.readValue(file.toFile(), Map.class);
        assertThat(draft.get("id")).isEqualTo("ai_ab12cd34");
        assertThat(draft.get("enabled")).isEqualTo(false);
        assertThat(draft.get("research_only")).isEqualTo(true);
        assertThat(draft.get("source")).isEqualTo("ai_iterate");
        assertThat(draft.get("description")).isEqualTo("涨跌幅大于3%");
        assertThat(library.find(42, "csg_ai_ab12cd34")).isNotNull();

        // 覆盖写沿用盘上 created_at（编辑不漂移，控制器治理口径同源）
        String createdAt = String.valueOf(draft.get("created_at"));
        SignalAiDefinition.Definition improved = SignalAiDefinition.parseAndValidate(Map.of(
                "name", "收紧",
                "conditions", List.of(Map.of("left", "change_pct", "op", ">", "right", "5"))));
        library.saveDraft(42, "ai_ab12cd34", improved, null);
        Map<String, Object> overwritten = JSON.readValue(file.toFile(), Map.class);
        assertThat(overwritten.get("created_at")).isEqualTo(createdAt);
        assertThat(library.find(42, "csg_ai_ab12cd34").definition().name()).isEqualTo("收紧");
    }
}
