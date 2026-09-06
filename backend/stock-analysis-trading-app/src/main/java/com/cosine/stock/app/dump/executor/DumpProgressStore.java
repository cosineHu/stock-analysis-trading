package com.cosine.stock.app.dump.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

/**
 * dump 导入续传标记（票13 AC5：失败可重跑续传）。
 * 落盘 {dataDir}/kline_daily/.dump-progress.json：
 * {"completed":[{"key":"daily-k@2026-09-06","completedAt":"..."}]}。
 * dumpKey = {dumpType}@{UTC 日期}：当日同 dump 已完整导入 → 重跑跳过；
 * 失败的 dump 不写标记 → 重跑重新导入（UPSERT 幂等，已提交批次不重复、不回滚）。
 * 写入走临时文件原子替换，避免半截 JSON。
 */
public class DumpProgressStore {

    private final Path markerFile;
    private final ObjectMapper mapper = new ObjectMapper();

    public DumpProgressStore(String dataDir) {
        this.markerFile = Paths.get(dataDir, "kline_daily", ".dump-progress.json");
    }

    /** 该 dumpKey 是否已成功导入。 */
    public boolean completed(String dumpKey) {
        return completedKeys().contains(dumpKey);
    }

    /** 标记 dumpKey 成功（原子写）。 */
    public synchronized void markCompleted(String dumpKey) {
        try {
            Set<String> keys = new HashSet<>(completedKeys());
            keys.add(dumpKey);
            ObjectNode root = mapper.createObjectNode();
            ArrayNode completed = root.putArray("completed");
            keys.stream().sorted().forEach(key -> {
                ObjectNode entry = completed.addObject();
                entry.put("key", key);
                entry.put("completedAt", Instant.now().toString());
            });
            Files.createDirectories(markerFile.getParent());
            Path tmp = markerFile.resolveSibling(markerFile.getFileName() + "." + System.nanoTime() + ".tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
            Files.move(tmp, markerFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("dump progress marker write failed: " + markerFile, e);
        }
    }

    private Set<String> completedKeys() {
        if (!Files.exists(markerFile)) {
            return Set.of();
        }
        try {
            return new HashSet<>(mapper.readTree(markerFile.toFile())
                    .path("completed")
                    .findValuesAsText("key"));
        } catch (IOException e) {
            // 半截/损坏的标记文件：视为无进度（重跑全量导入，幂等兜底）
            return Set.of();
        }
    }
}
