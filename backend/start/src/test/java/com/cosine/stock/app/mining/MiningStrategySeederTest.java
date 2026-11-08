package com.cosine.stock.app.mining;

import com.cosine.stock.infrastructure.config.DataProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 挖掘策略启动补种（上游 strategy_seeds.seed_missing_builtins 的 Java 面）语义钉：
 * <ul>
 *   <li>只补缺失同名文件、已有零写入（不覆盖用户自迁移/自编辑的策略）；</li>
 *   <li>{@code .seeded_v1} 幂等标记——标记存在不再种入（目录后来被清空也不复活）；</li>
 *   <li>{@code _} 前缀文件跳过（引擎把 _*.py 当依赖文件，不是策略——上游同款）；</li>
 *   <li>种子源 = cwd 逐级向上解析 vendored
 *       {@code external/tick-stock-panel/backend/app/strategy/seeds}；
 *       解析失败 warn 跳过，绝不阻塞启动；</li>
 *   <li>目标 dir = {@code MiningDataPlane.dataDir()}——{@code app.mining.data-dir}
 *       覆盖优先于 {@code app.data.dir}（worker 信封 data_dir 同源，只有种到
 *       worker 可见面才闭合 unknown strategy）。</li>
 * </ul>
 * 同包放置（start 测试源）以驱动包私有 core/resolver。
 */
class MiningStrategySeederTest {

    @TempDir
    Path temp;

    // ─────────────────────────────────────────────── 核心语义

    @Test
    void seedsMissingFilesOnlySkipsUnderscorePrefixAndWritesMarker() throws Exception {
        Path seeds = syntheticSeeds("ma_golden_cross.py", "macd_golden.py", "_helper.py");
        Path dataDir = temp.resolve("data");

        int written = seeder(dataDir.toString(), "").seed(dataDir, seeds);

        assertThat(written).as("只种 2 个 .py（_helper.py 跳过）").isEqualTo(2);
        Path custom = customDir(dataDir);
        assertThat(Files.readString(custom.resolve("ma_golden_cross.py"), StandardCharsets.UTF_8))
                .isEqualTo(Files.readString(seeds.resolve("ma_golden_cross.py"), StandardCharsets.UTF_8));
        assertThat(custom.resolve("_helper.py")).as("_ 前缀不是策略").doesNotExist();
        assertThat(Files.readString(custom.resolve(".seeded_v1"), StandardCharsets.UTF_8))
                .as("标记内容与上游同款格式").startsWith("seeded: ");
    }

    @Test
    void markerBlocksReseedingEvenAfterCustomDirectoryWiped() throws Exception {
        Path seeds = syntheticSeeds("ma_golden_cross.py");
        Path dataDir = temp.resolve("data");
        MiningStrategySeeder seeder = seeder(dataDir.toString(), "");
        assertThat(seeder.seed(dataDir, seeds)).isEqualTo(1);

        Path custom = customDir(dataDir);
        try (Stream<Path> entries = Files.list(custom)) {
            for (Path entry : entries.toList()) {
                if (entry.getFileName().toString().endsWith(".py")) {
                    Files.delete(entry);
                }
            }
        }

        assertThat(seeder.seed(dataDir, seeds))
                .as("标记存在（无论目录后来是否被清空）不再种入——上游幂等语义").isZero();
        assertThat(custom.resolve("ma_golden_cross.py")).as("被清空的策略不复活").doesNotExist();
    }

    @Test
    void existingStrategyFilesAreNeverOverwritten() throws Exception {
        Path seeds = syntheticSeeds("ma_golden_cross.py", "macd_golden.py");
        Path dataDir = temp.resolve("data");
        Path custom = customDir(dataDir);
        Files.createDirectories(custom);
        Files.writeString(custom.resolve("ma_golden_cross.py"), "# user-edited",
                StandardCharsets.UTF_8);

        int written = seeder(dataDir.toString(), "").seed(dataDir, seeds);

        assertThat(written).as("已有同名只缺 macd_golden").isEqualTo(1);
        assertThat(Files.readString(custom.resolve("ma_golden_cross.py"), StandardCharsets.UTF_8))
                .as("用户文件零写入").isEqualTo("# user-edited");
        assertThat(custom.resolve("macd_golden.py")).isRegularFile();
    }

    // ─────────────────────────────────────────────── 启动装配面

    @Test
    void startupResolvesVendoredSeedsViaCwdWalkUpAndSeedsAll() throws Exception {
        Path dataDir = temp.resolve("data");
        MiningStrategySeeder seeder = seeder(dataDir.toString(), "");

        Path vendored = seeder.resolveSeedsDir();
        assertThat(vendored).as("cwd 逐级向上解析 vendored seeds（仓库内开发/测试 cwd 均可命中）")
                .isNotNull();

        seeder.seedOnStartup();

        List<String> expected;
        try (Stream<Path> entries = Files.list(vendored)) {
            expected = entries.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".py") && !n.startsWith("_")).sorted().toList();
        }
        assertThat(expected).as("vendored 种子面非空（上游 seeds/*.py）").isNotEmpty();
        Path custom = customDir(dataDir);
        for (String name : expected) {
            assertThat(custom.resolve(name)).as("补种 " + name).isRegularFile();
        }
        assertThat(custom.resolve(".seeded_v1")).isRegularFile();
    }

    @Test
    void miningDataDirOverrideReceivesSeedsInsteadOfAppDataDir() {
        Path appData = temp.resolve("app-data");
        Path override = temp.resolve("mining-data");

        seeder(appData.toString(), override.toString()).seedOnStartup();

        assertThat(override.resolve("strategies").resolve("custom").resolve(".seeded_v1"))
                .as("app.mining.data-dir 覆盖优先——worker 信封 data_dir 同源").isRegularFile();
        assertThat(appData.resolve("strategies")).as("裸 app.data.dir 不被补种").doesNotExist();
    }

    @Test
    void unresolvableSeedsDirSkipsWithoutBlockingStartup() {
        Path dataDir = temp.resolve("data");
        MiningStrategySeeder seeder = new MiningStrategySeeder(plane(dataDir.toString(), "")) {
            @Override
            Path resolveSeedsDir() {
                return null;
            }
        };

        assertThatCode(seeder::seedOnStartup).doesNotThrowAnyException();
        assertThat(customDir(dataDir).resolve(".seeded_v1"))
                .as("解析失败零写入（不落标记——后续可重试）").doesNotExist();
    }

    // ─────────────────────────────────────────────── 夹具

    private MiningStrategySeeder seeder(String appDataDir, String miningDataDirOverride) {
        return new MiningStrategySeeder(plane(appDataDir, miningDataDirOverride));
    }

    private MiningDataPlane plane(String appDataDir, String miningDataDirOverride) {
        MiningSidecarProperties props = new MiningSidecarProperties();
        props.setDataDir(miningDataDirOverride);
        DataProperties data = new DataProperties();
        data.setDir(appDataDir);
        return new MiningDataPlane(props, data);
    }

    private static Path customDir(Path dataDir) {
        return dataDir.resolve("strategies").resolve("custom");
    }

    private Path syntheticSeeds(String... names) throws IOException {
        Path seeds = temp.resolve("seeds-" + names[0]);
        Files.createDirectories(seeds);
        for (String name : names) {
            Files.writeString(seeds.resolve(name), "# seed " + name + "\n", StandardCharsets.UTF_8);
        }
        return seeds;
    }
}
