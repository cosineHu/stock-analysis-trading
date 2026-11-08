package com.cosine.stock.testsupport;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * 挖掘夹具共享：按上游「策略去内置化」新契约（b8303417f，worker 策略面只扫
 * data_dir/strategies/{custom,ai,composite}，seeds/ 仅为升级迁移面不进 worker），
 * 把请求引用的 ma_golden_cross 种子补入 DATA_DIR/strategies/custom——
 * MiningApiFlowTest / MiningSidecarProcessBoundaryTest / MiningSidecarDualRunConsistencyTest
 * 三家真 worker 夹具共用。
 */
public final class MiningStrategySeed {

    private MiningStrategySeed() {
    }

    /** 种子文件名（请求 fixture 引用的策略 id）。 */
    public static final String SEED_FILE = "ma_golden_cross.py";

    /** vendored seeds 目录（cwd 逐级向上——与 MiningStrategySeeder.resolveSeedsDir 同算法）。 */
    public static Path vendoredSeedsDir() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("external").resolve("tick-stock-panel")
                    .resolve("backend").resolve("app").resolve("strategy").resolve("seeds");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("vendored seeds 目录不在仓库内（cwd 错误）");
    }

    /** vendored 种子文件名全集（.py、跳过 _ 前缀、升序——与补种面同过滤）。 */
    public static List<String> vendoredSeedNames() throws Exception {
        try (var stream = Files.list(vendoredSeedsDir())) {
            return stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".py") && !n.startsWith("_"))
                    .sorted().toList();
        }
    }

    /** 把 vendored seeds/{SEED_FILE} 拷入 dataDir/strategies/custom/（幂等覆盖）。 */
    public static void seedGoldenCross(Path dataDir) throws Exception {
        Path seed = Path.of("..", "..", "external", "tick-stock-panel", "backend",
                "app", "strategy", "seeds", SEED_FILE);
        if (!Files.isRegularFile(seed)) {
            seed = Path.of("..", "..", "..", "..", "external", "tick-stock-panel",
                    "backend", "app", "strategy", "seeds", SEED_FILE);
        }
        Path target = dataDir.resolve("strategies").resolve("custom").resolve(SEED_FILE);
        Files.createDirectories(target.getParent());
        Files.copy(seed.normalize(), target, StandardCopyOption.REPLACE_EXISTING);
    }
}
