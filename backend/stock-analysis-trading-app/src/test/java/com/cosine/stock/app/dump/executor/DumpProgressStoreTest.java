package com.cosine.stock.app.dump.executor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 票13 AC5：续传标记持久化——成功标记跨进程可读（重跑跳过），
 * 未标记的（失败的）不跳过；损坏标记文件按无进度处理（幂等重跑兜底）。
 */
class DumpProgressStoreTest {

    @TempDir
    Path dataDir;

    @Test
    void markAndReadCompletedAcrossInstances() {
        DumpProgressStore writer = new DumpProgressStore(dataDir.toString());
        assertThat(writer.completed("daily-k@2026-09-06")).isFalse();

        writer.markCompleted("daily-k@2026-09-06");

        // 新实例（模拟进程重启后重跑）读到同一标记
        DumpProgressStore reader = new DumpProgressStore(dataDir.toString());
        assertThat(reader.completed("daily-k@2026-09-06")).isTrue();
        assertThat(reader.completed("daily-k-10d@2026-09-06")).isFalse();
        assertThat(reader.completed("daily-k@2026-09-05")).isFalse();
    }

    @Test
    void markerFileLivesInsideKlineDailyLayout() throws Exception {
        DumpProgressStore store = new DumpProgressStore(dataDir.toString());
        store.markCompleted("daily-k@2026-09-06");
        assertThat(Files.exists(dataDir.resolve("kline_daily/.dump-progress.json"))).isTrue();
    }

    @Test
    void corruptedMarkerTreatedAsNoProgress() throws Exception {
        Path marker = dataDir.resolve("kline_daily");
        Files.createDirectories(marker);
        Files.writeString(marker.resolve(".dump-progress.json"), "{not-json");
        DumpProgressStore store = new DumpProgressStore(dataDir.toString());
        assertThat(store.completed("daily-k@2026-09-06")).isFalse();
    }
}
