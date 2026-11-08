package com.cosine.stock.app.mining;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 挖掘策略启动补种（ApplicationReadyEvent；上游
 * {@code strategy_seeds.seed_missing_builtins} 的 Java 面）。
 *
 * <p><b>缺口</b>：上游「策略去内置化」后 worker 策略面只扫
 * {@code DATA_DIR/strategies/{custom,ai,composite}} + vendored
 * {@code strategy/research}（{@code mining_worker._strategy_dirs}）；而本仓 Java
 * 提交面 {@code StrategyRegistry.withBuiltinDefaults()} 无条件放行 26 个内置 id
 * （{@code MiningRunExe} 的 strategy_ids ⊂ 注册表校验）——生产 DATA_DIR 的
 * custom/ 缺文件时，请求在 Java 侧放行、worker 端报
 * {@code unknown strategy: <id>} → run 必败。启动时把 vendored
 * {@code external/tick-stock-panel/backend/app/strategy/seeds/*.py} 补入
 * custom/（同名 25 id 与注册表对齐）闭合缺口。
 *
 * <p><b>语义（上游三件，逐字对齐）</b>：只补缺失同名文件、已有零写入（不覆盖
 * 用户自迁移/自编辑）；{@code .seeded_v1} 幂等标记——存在即整体跳过，目录后来
 * 被清空也不复活；{@code _} 前缀文件跳过（引擎把 _*.py 当依赖文件，不是策略）。
 *
 * <p><b>与上游的偏差（声明）</b>：
 * <ol>
 *   <li><b>无 fresh-install 跳过分支</b>：上游 {@code _has_upgrade_traces} 服务
 *       TSP standalone 旧用户迁移（新装策略库刻意为空）；本仓 26 个 id 无条件
 *       暴露在提交校验/策略目录产品面——新装 DATA_DIR 同样需要补种，否则缺口
 *       仍在，故去掉该分支、始终补（三件语义不变）；</li>
 *   <li><b>目标 dir = {@link MiningDataPlane#dataDir()}</b>（{@code
 *       app.mining.data-dir} 覆盖优先于 {@code app.data.dir}）——工单字面
 *       {@code {app.data.dir}} 在缺省配置下同值；覆盖配置下只有种到 worker 信封
 *       {@code data_dir}（{@code MiningSidecarLauncher.envelope} 同源）才闭合
 *       unknown strategy；</li>
 *   <li><b>无 {@code _validate_safety}</b>：上游纵深防御调 Python AI 生成器；
 *       种子为 vendored 只读源、字节级 {@link Files#copy} 原样落盘，启动零
 *       python 依赖。</li>
 * </ol>
 *
 * <p><b>失败面</b>：种子源解析失败 / IO 异常一律 warn 跳过——补种是启动旁路
 * （上游「校验失败跳过不阻断启动」同款纪律），绝不阻塞应用就绪；不落标记，
 * 下次启动可重试。
 */
@Component
public class MiningStrategySeeder {

    private static final Logger log = LoggerFactory.getLogger(MiningStrategySeeder.class);

    /** 幂等标记（上游同名——TSP 升级用户已有标记的环境 Java 侧同样尊重）。 */
    static final String MARKER_FILE = ".seeded_v1";

    private final MiningDataPlane dataPlane;

    public MiningStrategySeeder(MiningDataPlane dataPlane) {
        this.dataPlane = dataPlane;
    }

    /** 启动后补种（旁路：解析失败/IO 异常 warn 跳过，不阻塞就绪）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void seedOnStartup() {
        Path seedsDir = resolveSeedsDir();
        if (seedsDir == null) {
            log.warn("mining strategy seeds: vendored seeds 目录不可解析"
                    + "（external/tick-stock-panel/backend/app/strategy/seeds），跳过补种");
            return;
        }
        Path customDir = dataPlane.dataDir().resolve("strategies").resolve("custom");
        try {
            int written = seed(dataPlane.dataDir(), seedsDir);
            if (written > 0) {
                log.info("mining strategy seeds: 补种 {} 个策略到 {}", written, customDir);
            }
        } catch (Exception e) {
            log.warn("mining strategy seeds: 补种失败（跳过不阻塞启动，下次启动重试）: {}",
                    e.toString());
        }
    }

    /**
     * 核心补种（上游 seed_missing_builtins 三件语义）：marker 存在 → 0；
     * 逐文件只补缺失（{@code _} 前缀跳过、字节级拷贝）；落标记
     * {@code seeded: <n>}。返回写入数。
     */
    int seed(Path dataDir, Path seedsDir) throws IOException {
        Path customDir = dataDir.resolve("strategies").resolve("custom");
        Files.createDirectories(customDir);
        Path marker = customDir.resolve(MARKER_FILE);
        if (Files.exists(marker)) {
            return 0;
        }
        int written = 0;
        try (Stream<Path> entries = Files.list(seedsDir)) {
            List<Path> seeds = entries
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.endsWith(".py") && !name.startsWith("_")
                                && Files.isRegularFile(p);
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path seed : seeds) {
                Path target = customDir.resolve(seed.getFileName().toString());
                if (Files.exists(target)) {
                    continue;   // 已有一律不覆盖（含部分迁移过的老环境零缺口补全）
                }
                Files.copy(seed, target, StandardCopyOption.REPLACE_EXISTING);
                written++;
            }
        }
        Files.writeString(marker, "seeded: " + written + "\n", StandardCharsets.UTF_8);
        return written;
    }

    /**
     * vendored seeds 解析：cwd 逐级向上找
     * {@code external/tick-stock-panel/backend/app/strategy/seeds}
     * （{@code MiningSidecarLauncher.resolveWorkerScript} 同款算法——测试与生产
     * 同源解析）。不可解析返回 null（调用方 warn 跳过）。
     */
    Path resolveSeedsDir() {
        for (Path dir = Paths.get("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("external").resolve("tick-stock-panel")
                    .resolve("backend").resolve("app").resolve("strategy").resolve("seeds");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}
