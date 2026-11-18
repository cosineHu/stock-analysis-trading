package com.cosine.stock.app.research;

import java.nio.file.Path;
import java.util.List;

import com.cosine.stock.app.research.ResearchArtifactStore.Artifact;
import com.cosine.stock.app.research.ResearchArtifactStore.Context;
import com.cosine.stock.app.research.ResearchArtifactStore.Evidence;
import com.cosine.stock.infrastructure.config.DataProperties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 研究工件存储（M12-P2）：版本序列 / 容量裁尾 / per-user 隔离 / 损坏降级空。
 * 真文件 IO（@TempDir）——JSON 往返与原子写语义是本票最易回归点。
 */
class ResearchArtifactStoreTest {

    @TempDir
    Path dir;

    private ResearchArtifactStore store() {
        DataProperties props = new DataProperties();
        props.setDir(dir.toAbsolutePath().toString());
        return new ResearchArtifactStore(props);
    }

    private Artifact draft(String subject, String conclusion) {
        return new Artifact(null, subject, "标题", "assistant", conclusion,
                List.of(new Evidence("regime", "latest")),
                List.of("龙虎榜不可用"),
                new Context("repair", "weak", 12, "2026-11-17"),
                0, 0);
    }

    @Test
    void sameSubjectVersionsIncrementIndependently() {
        ResearchArtifactStore s = store();
        Artifact v1 = s.add(1L, draft("600519.SH", "第一次判断"));
        Artifact v2 = s.add(1L, draft("600519.SH", "修复后的判断"));
        Artifact other = s.add(1L, draft("000001.SZ", "另一标的"));
        assertThat(v1.version()).isEqualTo(1);
        assertThat(v2.version()).isEqualTo(2);
        assertThat(other.version()).isEqualTo(1);   // 不同 subject 各自从 1 起
        assertThat(s.bySubject(1L, "600519.SH")).hasSize(2);
        assertThat(s.bySubject(1L, "600519.SH").get(0).version()).isEqualTo(2);   // 最新在前
        assertThat(s.subjects(1L)).hasSize(2);
    }

    @Test
    void roundTripKeepsSnakeContractKeysAndMissingEvidence() throws Exception {
        ResearchArtifactStore s = store();
        s.add(1L, draft("600519.SH", "判断正文"));
        // 真文件落盘 → 新实例重读（JSON 往返）
        ResearchArtifactStore fresh = store();
        List<Artifact> all = fresh.load(1L);
        assertThat(all).hasSize(1);
        Artifact a = all.get(0);
        assertThat(a.id()).startsWith("art_");
        assertThat(a.context().watchCount()).isEqualTo(12);
        assertThat(a.context().asOfDate()).isEqualTo("2026-11-17");
        assertThat(a.evidence().get(0).kind()).isEqualTo("regime");
        assertThat(a.missing()).containsExactly("龙虎榜不可用");
        // 落盘文件契约键显式 snake（Jackson3 accessor 名序列化回归锚）
        Path file = dir.resolve("user_data").resolve("artifacts").resolve("1")
                .resolve("artifacts.json");
        String raw = java.nio.file.Files.readString(file).contains("\"watch_count\"")
                ? "snake" : "camel";
        assertThat(raw).isEqualTo("snake");
    }

    @Test
    void usersAreIsolatedAndCorruptFileDegradesToEmpty() throws Exception {
        ResearchArtifactStore s = store();
        s.add(1L, draft("600519.SH", "用户1的判断"));
        assertThat(s.load(2L)).isEmpty();   // per-user 隔离
        // 损坏文件 → 空表不抛（历史读不出不该挡列表页）
        Path file = dir.resolve("user_data").resolve("artifacts").resolve("3")
                .resolve("artifacts.json");
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Files.writeString(file, "{not json");
        assertThat(store().load(3L)).isEmpty();
    }

    @Test
    void searchFiltersBySubjectAndTextWithLimit() {
        ResearchArtifactStore s = store();
        s.add(1L, draft("600519.SH", "修复初期防守为主"));
        s.add(1L, draft("600519.SH", "试仓一半止损 1440"));
        s.add(1L, draft("000001.SZ", "修复期箱体操作"));
        assertThat(s.search(1L, "600519", null, 20)).hasSize(2);
        assertThat(s.search(1L, "600519", "止损", 20)).hasSize(1);
        assertThat(s.search(1L, null, "修复", 20)).hasSize(2);   // 跨 subject：000001「修复期箱体」+ 600519「修复初期」，第三版不含
        assertThat(s.search(1L, null, null, 1)).hasSize(1);
        assertThat(s.search(2L, "600519", null, 20)).isEmpty();
    }

    @Test
    void capacityTrimsOldestAndExportCarriesFullHistory() {
        ResearchArtifactStore s = store();
        for (int i = 0; i < ResearchArtifactStore.MAX_ARTIFACTS + 10; i++) {
            s.add(1L, draft("600519.SH", "判断 v" + (i + 1)));
        }
        assertThat(s.load(1L)).hasSize(ResearchArtifactStore.MAX_ARTIFACTS);
        // 版本号连续性：裁尾保留最新 → 最高版本仍可追溯
        List<Artifact> remaining = s.bySubject(1L, "600519.SH");
        assertThat(remaining.get(0).version()).isEqualTo(ResearchArtifactStore.MAX_ARTIFACTS + 10);
        // 导出：版本倒序 + 结论 + 证据 + missing 四段全在
        String md = s.exportMarkdown(1L, "600519.SH");
        assertThat(md).contains("# 研究档案 · 600519.SH");
        assertThat(md).contains("### 结论").contains("### 证据").contains("### 缺失证据");
        assertThat(md).contains("`regime` latest");
        assertThat(md).contains("龙虎榜不可用");
    }
}
