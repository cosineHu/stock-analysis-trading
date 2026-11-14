package com.cosine.stock.app.strategy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 策略配置持久化（checkpoint §二十七；上游 app/strategy/config.py 语义逐条
 * 断言）：save 全量覆盖写、patch 读-改-写、delete 幂等、load fail-open
 * （缺失/损坏 → 空 Map）、normalize（basic_filter 清 null 值键）。
 */
class StrategyConfigExeTest {

    @TempDir
    Path dir;

    private StrategyConfigExe exe() {
        return new StrategyConfigExe(dir.toString());
    }

    @Test
    void saveIsFullOverwriteAndLoadFailsOpen() throws Exception {
        exe().save(7L, "ma_golden_cross", Map.of(
                "name", "改名", "params", Map.of("min_boards", 4)));
        assertThat(exe().load(7L, "ma_golden_cross"))
                .containsEntry("name", "改名")
                .containsKey("params");
        // 全量覆盖写：新 save 不含旧键（上游 save_override 同语义）
        exe().save(7L, "ma_golden_cross", Map.of("display_limit", 5));
        assertThat(exe().load(7L, "ma_golden_cross"))
                .containsEntry("display_limit", 5)
                .doesNotContainKey("name");
        // 缺失/损坏 → 空 Map（fail-open，上游 load_override 同语义）
        assertThat(exe().load(7L, "absent")).isEmpty();
        Path file = dir.resolve("user_data").resolve("strategy_overrides")
                .resolve("7").resolve("broken.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{not json");
        assertThat(exe().load(7L, "broken")).isEmpty();
        assertThat(exe().loadAll(7L)).doesNotContainKey("broken");
    }

    @Test
    void patchMergesIntoExistingWithoutLoss() {
        Map<String, Object> initial = new LinkedHashMap<>();
        initial.put("name", "改名");
        initial.put("params", Map.of("min_boards", 4));
        exe().save(7L, "ma_golden_cross", initial);
        // patch 只动提交键
        exe().patch(7L, "ma_golden_cross", Map.of("display_limit", 5));
        assertThat(exe().load(7L, "ma_golden_cross"))
                .containsEntry("name", "改名")
                .containsEntry("display_limit", 5);
        // patch 覆盖同名键
        exe().patch(7L, "ma_golden_cross", Map.of("display_limit", 9));
        assertThat(exe().load(7L, "ma_golden_cross")).containsEntry("display_limit", 9);
    }

    @Test
    void deleteIsIdempotentAndPerUser() {
        exe().save(7L, "ma_golden_cross", Map.of("name", "改名"));
        assertThat(exe().load(7L, "ma_golden_cross")).isNotEmpty();
        // 其他用户隔离（per-user 目录）
        assertThat(exe().load(8L, "ma_golden_cross")).isEmpty();
        exe().delete(7L, "ma_golden_cross");
        assertThat(exe().load(7L, "ma_golden_cross")).isEmpty();
        // 幂等：再删不抛（上游 delete_override 文件缺席同语义）
        exe().delete(7L, "ma_golden_cross");
    }

    @Test
    void normalizeCleansNullBasicFilterKeys() {
        Map<String, Object> overrides = new LinkedHashMap<>();
        Map<String, Object> bf = new LinkedHashMap<>();
        bf.put("price_min", 5.0);
        bf.put("amount_min", null);
        overrides.put("basic_filter", bf);
        exe().save(7L, "s", overrides);
        Map<String, Object> loaded = exe().load(7L, "s");
        assertThat(loaded).containsKey("basic_filter");
        @SuppressWarnings("unchecked")
        Map<String, Object> cleaned = (Map<String, Object>) loaded.get("basic_filter");
        assertThat(cleaned).containsEntry("price_min", 5.0).doesNotContainKey("amount_min");
        // 全 null basic_filter 整个移除（上游 normalize_override 同语义）
        Map<String, Object> allNullBf = new LinkedHashMap<>();
        allNullBf.put("price_min", null);
        exe().save(7L, "s", Map.of("basic_filter", allNullBf));
        assertThat(exe().load(7L, "s")).doesNotContainKey("basic_filter");
    }
}
